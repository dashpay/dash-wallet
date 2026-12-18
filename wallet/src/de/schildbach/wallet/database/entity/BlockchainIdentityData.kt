/*
 * Copyright 2023 Dash Core Group.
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

package de.schildbach.wallet.database.entity

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.common.base.Stopwatch
import de.schildbach.wallet.data.InvitationLinkData
import de.schildbach.wallet.service.platform.PendingNameOnlyRetry
import de.schildbach.wallet.service.platform.PlatformService
import de.schildbach.wallet.service.platform.RequestedNameContext
import de.schildbach.wallet.service.platform.RequestedNameJournal
import de.schildbach.wallet.service.platform.VerifyLinkObligation
import de.schildbach.wallet.service.platform.VerifyLinkObligationStore
import org.dashj.platform.sdk.platform.Names
import de.schildbach.wallet.service.platform.recoverySeedRecord
import de.schildbach.wallet.service.platform.serializeIdentityToleratingContractBounds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.evolution.AssetLockTransaction
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.authentication.AuthenticationGroupExtension
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.data.BaseConfig
import org.dashj.platform.dashpay.IdentityStatus
import org.dashj.platform.dashpay.UsernameRequestStatus
import org.dashj.platform.dashpay.UsernameStatus
import org.dashj.platform.dpp.identity.Identity
import org.dashj.platform.dpp.toHex
import org.dashj.platform.dpp.util.Converters
import org.dashj.platform.sdk.KeyType
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton
import androidx.core.net.toUri
import org.slf4j.Logger

enum class IdentityCreationState {
    NONE,   // this should always be the first value
    UPGRADING_WALLET,
    CREDIT_FUNDING_TX_CREATING,
    CREDIT_FUNDING_TX_SENDING,
    CREDIT_FUNDING_TX_SENT,
    CREDIT_FUNDING_TX_CONFIRMED,
    IDENTITY_REGISTERING,
    IDENTITY_REGISTERED,
    PREORDER_SECONDARY_REGISTERING,
    PREORDER_SECONDARY_REGISTERED,
    USERNAME_SECONDARY_REGISTERING,
    USERNAME_SECONDARY_REGISTERED,
    PREORDER_REGISTERING,
    PREORDER_REGISTERED,
    USERNAME_REGISTERING,
    USERNAME_REGISTERED,
    DASHPAY_PROFILE_CREATING,
    DASHPAY_PROFILE_CREATED,
    REQUESTED_NAME_CHECKING,
    REQUESTED_NAME_CHECKED,
    REQUESTED_NAME_LINK_SAVING,
    REQUESTED_NAME_LINK_SAVED,
    VOTING,
    DONE,
    DONE_AND_DISMISS // this should always be the last value
}

class BlockchainIdentityData(
    creationState: IdentityCreationState = IdentityCreationState.NONE,
    creationStateErrorMessage: String?,
    username: String?,
    usernameSecondary: String?,
    userId: String?,
    restoring: Boolean,
    creditFundingTxId: Sha256Hash? = null,
    usingInvite: Boolean = false,
    invite: InvitationLinkData? = null,
    verificationLink: String? = null,
    cancelledVerificationLink: Boolean? = null,
    usernameRequested: UsernameRequestStatus? = null,
    votingPeriodStart: Long? = null,
    // Extended properties specific to full identity data
    identity: Identity? = null,
    var preorderSalt: ByteArray? = null,
    var preorderSaltSecondary: ByteArray? = null,
    var registrationStatus: IdentityStatus? = null,
    var usernameStatus: UsernameStatus? = null,
    var usernameSecondaryStatus: UsernameStatus? = null,
    var creditBalance: Coin? = null,
    var activeKeyCount: Int? = null,
    var totalKeyCount: Int? = null,
    var keysCreated: Long? = null,
    var currentMainKeyIndex: Int? = null,
    var currentMainKeyType: KeyType? = null
) : BlockchainIdentityBaseData(
    creationState = creationState,
    creationStateErrorMessage = creationStateErrorMessage,
    username = username,
    usernameSecondary = usernameSecondary,
    userId = userId,
    restoring = restoring,
    creditFundingTxId = creditFundingTxId,
    usingInvite = usingInvite,
    invite = invite,
    requestedUsername = username, // Map username to requestedUsername
    verificationLink = verificationLink,
    cancelledVerificationLink = cancelledVerificationLink,
    usernameRequested = usernameRequested,
    votingPeriodStart = votingPeriodStart
) {

    companion object {
        private val log: Logger = LoggerFactory.getLogger(BlockchainIdentityData::class.java)
    }

    private var creditFundingTransactionCache: AssetLockTransaction? = null

    private val identityLock = Any()
    private var identityValue: Identity? = identity

    /** The stored blob of a loaded record until [identity] is first read or assigned; see [deferStoredIdentity]. */
    private var storedIdentityHex: String? = null
    private var storedIdentityDecoder: ((String) -> Identity)? = null

    /**
     * The legacy identity. On a loaded record the stored blob is decoded on the first read, once:
     * decoding needs the legacy Platform client, which most readers of the record never use. A
     * failed decode throws to the reader and is retried on the next read. Assigning replaces the
     * stored blob, as before.
     */
    var identity: Identity?
        get() = synchronized(identityLock) {
            val hex = storedIdentityHex
            val decoder = storedIdentityDecoder
            if (hex != null && decoder != null) {
                identityValue = decoder(hex)
                storedIdentityHex = null
                storedIdentityDecoder = null
            }
            identityValue
        }
        set(value) = synchronized(identityLock) {
            identityValue = value
            storedIdentityHex = null
            storedIdentityDecoder = null
        }

    /** Sets the stored [hex] blob that [identity] decodes with [decoder] when first read. */
    internal fun deferStoredIdentity(hex: String, decoder: (String) -> Identity) = synchronized(identityLock) {
        identityValue = null
        storedIdentityHex = hex
        storedIdentityDecoder = decoder
    }

    /**
     * The identity blob to store: the loaded blob unchanged while [identity] was never read or
     * assigned (no decode), otherwise [identity] serialized tolerantly; null writes nothing.
     */
    internal fun identityHexToStore(): String? = synchronized(identityLock) {
        // Serialize tolerantly: the wallet's own 6-key identities carry
        // contract bounds on keys 4/5 that the legacy dashj CBOR encoder
        // cannot serialize (`No converter for SingleContractDocumentType`).
        // A faithful toBuffer() throws here and stalls identity creation at
        // IDENTITY_REGISTERING. This strips the bounds from the LOCAL cache
        // blob only; the on-chain registration (SDK path) keeps them.
        storedIdentityHex ?: identityValue?.let { serializeIdentityToleratingContractBounds(it).toHex() }
    }

    init {
        // debug only
        log.info("creation: {}", this)
    }

    fun findAssetLockTransaction(wallet: Wallet?): AssetLockTransaction? {
        if (super.creditFundingTxId == null) {
            val authExtension =
                wallet!!.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as AuthenticationGroupExtension
            val list = authExtension.assetLockTransactions
            list.sortBy { it.updateTime }
            return if (list.isEmpty()) null else list.first()
        }
        if (wallet != null) {
            val watch1 = Stopwatch.createStarted()
            creditFundingTransactionCache = wallet.getTransaction(super.creditFundingTxId)?.run {
                log.info("loading wallet.getTransaction: {}", watch1)
                val authExtension = wallet.getKeyChainExtension(AuthenticationGroupExtension.EXTENSION_ID) as AuthenticationGroupExtension
                val watch2 = Stopwatch.createStarted()
                val result = authExtension.getAssetLockTransaction(this)
                log.info("loading getAssetLockTransaction: {}", watch2)
                result
            }
        }
        return creditFundingTransactionCache
    }

    @Deprecated("use userId instead", ReplaceWith("userId"))
    fun getIdentity(wallet: Wallet?): String? = findAssetLockTransaction(wallet)?.identityId?.toStringBase58()

    fun getErrorMetadata() = super.creationStateErrorMessage?.let {
            val metadataIndex = it.indexOf("Metadata(")
            it.substring(metadataIndex)
    }

    // Note: These properties are now immutable in the parent class, 
    // so this method needs to be reconsidered or removed
     fun finishRestoration() {
         this.restoring = false
         this.creationStateErrorMessage = null
     }

    val activeUsername: String?
        get() = if (showSecondaryUsername) {
            usernameSecondary
        } else {
            username
        }

    val showSecondaryUsername: Boolean
        get() = showsSecondaryUsername(creationState, usernameSecondary, usernameSecondaryStatus)

    val hasUsername: Boolean
        get() = creationComplete || showSecondaryUsername

    override fun toString(): String {
        return "BlockchainIdentityData($creationState, $username, $usernameStatus, $usernameSecondary, $usernameSecondaryStatus, $userId)"
    }
}

/**
 * [BlockchainIdentityData.showSecondaryUsername] of the stored fields: the primary name is
 * contested and still in its vote ([IdentityCreationState.VOTING]), and the instant secondary
 * name is confirmed, so the identity is usable under the secondary name.
 */
fun showsSecondaryUsername(
    creationState: IdentityCreationState,
    usernameSecondary: String?,
    usernameSecondaryStatus: UsernameStatus?
): Boolean = creationState == IdentityCreationState.VOTING &&
    usernameSecondary != null &&
    usernameSecondaryStatus == UsernameStatus.CONFIRMED

/** The fields a name-only retry changes when it replaces the name or records its error. */
data class IdentityRecordKey(
    val userId: String?,
    val username: String?,
    val creationState: IdentityCreationState,
    val errorMessage: String?
) {
    companion object {
        fun of(data: BlockchainIdentityData) =
            IdentityRecordKey(data.userId, data.username, data.creationState, data.creationStateErrorMessage)
    }
}

@Singleton
open class BlockchainIdentityConfig @Inject constructor(
    private val context: Context,
    walletDataProvider: WalletDataProvider,
    private val platformService: PlatformService
) : BaseConfig(
    context,
    PREFERENCES_NAME,
    walletDataProvider,
    migrations = listOf()
), RequestedNameJournal, VerifyLinkObligationStore {
    companion object {
        const val PREFERENCES_NAME = "platform-identity"

        val CREATION_STATE = stringPreferencesKey("creation_state")
        val CREATION_STATE_ERROR_MESSAGE = stringPreferencesKey("creation_state_error_message")
        val USERNAME = stringPreferencesKey("username")
        val USERNAME_SECONDARY = stringPreferencesKey("username_secondary")
        val IDENTITY_ID = stringPreferencesKey("identity_id")
        val RESTORING = booleanPreferencesKey("restoring")
        val ASSET_LOCK_TXID = stringPreferencesKey("asset_lock_txid")
        val USING_INVITE = booleanPreferencesKey("using_invite")
        val INVITE_LINK = stringPreferencesKey("invite_link")
        val PREORDER_SALT = stringPreferencesKey("preorder_salt")
        val PREORDER_SALT_SECONDARY = stringPreferencesKey("preorder_salt_secondary")
        val IDENTITY_REGISTRATION_STATUS = stringPreferencesKey("identity_registration_status")
        val USERNAME_REGISTRATION_STATUS = stringPreferencesKey("username_registration_status")
        val USERNAME_SECONDARY_REGISTRATION_STATUS = stringPreferencesKey("username_secondary_registration_status")

        val IDENTITY = stringPreferencesKey("identity")
        val BALANCE = longPreferencesKey("identity_balance")

        val REQUESTED_USERNAME_LINK = stringPreferencesKey("requested_username_link")
        val CANCELED_REQUESTED_USERNAME_LINK = booleanPreferencesKey("cancelled_requested_username_link")
        val USERNAME_REQUESTED = stringPreferencesKey("username_requested")
        val VOTING_PERIOD_START = longPreferencesKey("voting_period_start")

        /**
         * The WorkManager request id (UUID string) of the Buy Credits purchase
         * that last reached the SDK hand-off, written DURABLY by
         * [de.schildbach.wallet.service.platform.work.PerformTopUpWorker]
         * right before its SDK top-up call. On a worker execution whose own id
         * matches this value, the run is a RERUN of a purchase that already
         * reached the SDK once (the process died mid-flight) — the signal that
         * an "already consumed" resume rejection means this purchase's own
         * credits landed, so the pipeline must never fresh-build a second
         * asset lock (see [SdkTransparentTopUp.topUp]'s newUserIntent).
         */
        val TOP_UP_WORK_SDK_STARTED_ID = stringPreferencesKey("top_up_work_sdk_started_id")

        /**
         * The names last requested for an identity ([RequestedNameContext]), kept apart from
         * [USERNAME]/[USERNAME_SECONDARY], which recovery rewrites from the chain.
         */
        val REQUESTED_NAMES_IDENTITY_ID = stringPreferencesKey("requested_names_identity_id")
        val REQUESTED_NAMES_USERNAME = stringPreferencesKey("requested_names_username")
        val REQUESTED_NAMES_USERNAME_SECONDARY = stringPreferencesKey("requested_names_username_secondary")

        /** A name-only retry of the requested names is in flight; see [RequestedNameJournal]. */
        val NAME_ONLY_RETRY_PENDING = booleanPreferencesKey("name_only_retry_pending")

        /** The pending [VerifyLinkObligation] (see [VerifyLinkObligationStore]). */
        val VERIFY_LINK_IDENTITY_ID = stringPreferencesKey("verify_link_identity_id")
        val VERIFY_LINK_LABEL = stringPreferencesKey("verify_link_label")
        val VERIFY_LINK_URL = stringPreferencesKey("verify_link_url")
        val VERIFY_LINK_ATTEMPT_AT = longPreferencesKey("verify_link_attempt_at")
        val VERIFY_LINK_UNCERTAIN = booleanPreferencesKey("verify_link_uncertain")
        val VERIFY_LINK_SETTLED_IDENTITY_ID = stringPreferencesKey("verify_link_settled_identity_id")
        val VERIFY_LINK_SETTLED_LABEL = stringPreferencesKey("verify_link_settled_label")
        val VERIFY_LINK_SETTLED_URL = stringPreferencesKey("verify_link_settled_url")
        private val log = LoggerFactory.getLogger(BlockchainIdentityConfig::class.java)

        private fun putRequestedNames(prefs: MutablePreferences, request: RequestedNameContext) {
            prefs[REQUESTED_NAMES_IDENTITY_ID] = request.identityIdBase58
            prefs[REQUESTED_NAMES_USERNAME] = request.username
            request.secondaryUsername?.let { prefs[REQUESTED_NAMES_USERNAME_SECONDARY] = it }
                ?: prefs.remove(REQUESTED_NAMES_USERNAME_SECONDARY)
        }

        /**
         * The single edit of [beginNameOnlyRetry]: the record a later "Try again" reads (identity
         * id, the requested names, restoring, the old name's request status) changes together with
         * the pending mark, so no partial write can drop the requested secondary.
         */
        internal fun writeNameOnlyRetryStart(prefs: MutablePreferences, request: RequestedNameContext) {
            putRequestedNames(prefs, request)
            prefs[IDENTITY_ID] = request.identityIdBase58
            prefs[USERNAME] = request.username
            // a secondary only when one is requested: a registered secondary stays
            request.secondaryUsername?.let { prefs[USERNAME_SECONDARY] = it }
            prefs[RESTORING] = false
            // the lost or locked status belonged to the old name
            prefs.remove(USERNAME_REQUESTED)
            prefs[NAME_ONLY_RETRY_PENDING] = true
            prefs[CREATION_STATE] = IdentityCreationState.USERNAME_REGISTERING.name
            prefs.remove(CREATION_STATE_ERROR_MESSAGE)
        }
    }

    /** Unlike ordinary preference reads, absence here must never be inferred from an I/O fallback. */
    fun observeIdentityPresence(): Flow<Boolean> = dataPreservingErrors.map { prefs ->
        IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: "NONE") != IdentityCreationState.NONE ||
            prefs.asMap().keys.any { it != CREATION_STATE }
    }

    private val identityData: Flow<BlockchainIdentityData> = data.map(::identityDataFrom)

    private fun identityDataFrom(prefs: Preferences): BlockchainIdentityData =
        BlockchainIdentityData(
            creationState = IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: "NONE"),
            creationStateErrorMessage = prefs[CREATION_STATE_ERROR_MESSAGE],
            username = prefs[USERNAME],
            usernameSecondary = prefs[USERNAME_SECONDARY],
            userId = prefs[IDENTITY_ID],
            restoring = prefs[RESTORING] ?: false,
            creditFundingTxId = prefs[ASSET_LOCK_TXID]?.let { Sha256Hash.wrap(it) },
            usingInvite = prefs[USING_INVITE] ?: false,
            invite = prefs[INVITE_LINK]?.let { InvitationLinkData(Uri.parse(it), false) },
            preorderSalt = prefs[PREORDER_SALT]?.let { Converters.fromHex(it) },
            preorderSaltSecondary = prefs[PREORDER_SALT_SECONDARY]?.let { Converters.fromHex(it) },
            registrationStatus = prefs[IDENTITY_REGISTRATION_STATUS]?.let { IdentityStatus.valueOf(it) },
            usernameStatus = prefs[USERNAME_REGISTRATION_STATUS]?.let { UsernameStatus.valueOf(it) },
            usernameSecondaryStatus = prefs[USERNAME_SECONDARY_REGISTRATION_STATUS]?.let { UsernameStatus.valueOf(it) },
            creditBalance = prefs[BALANCE]?.let { Coin.valueOf(it) },
            verificationLink = prefs[REQUESTED_USERNAME_LINK],
            cancelledVerificationLink = prefs[CANCELED_REQUESTED_USERNAME_LINK],
            usernameRequested = prefs[USERNAME_REQUESTED]?.let { UsernameRequestStatus.valueOf(it) },
            votingPeriodStart = prefs[VOTING_PERIOD_START]
        ).apply {
            // decoded only when read: decoding constructs the legacy Platform client
            prefs[IDENTITY]?.let { hex ->
                deferStoredIdentity(hex) { platformService.dpp.identity.createFromBuffer(Converters.fromHex(it)) }
            }
        }

    private val identityBaseData: Flow<BlockchainIdentityBaseData> = data
        .map { prefs ->
            BlockchainIdentityBaseData(
                creationState = IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: "NONE"),
                creationStateErrorMessage = prefs[CREATION_STATE_ERROR_MESSAGE],
                username = prefs[USERNAME],
                usernameSecondary = prefs[USERNAME_SECONDARY],
                userId = prefs[IDENTITY_ID],
                restoring = prefs[RESTORING] ?: false,
                creditFundingTxId = prefs[ASSET_LOCK_TXID]?.let { Sha256Hash.wrap(it) },
                usingInvite = prefs[USING_INVITE] ?: false,
                invite = prefs[INVITE_LINK]?.let { InvitationLinkData(it.toUri(), false) },
                verificationLink = prefs[REQUESTED_USERNAME_LINK],
                cancelledVerificationLink = prefs[CANCELED_REQUESTED_USERNAME_LINK],
                usernameRequested = prefs[USERNAME_REQUESTED]?.let { UsernameRequestStatus.valueOf(it) },
                votingPeriodStart = prefs[VOTING_PERIOD_START]
            )
        }

    suspend fun load() : BlockchainIdentityData? {
        val data = identityData.first()
        return if (data.creationState != IdentityCreationState.NONE) {
            data
        } else {
            null
        }
    }

    fun observe() : Flow<BlockchainIdentityData> {
        return identityData
    }

    /**
     * [observe] WITHOUT [data]'s IOException rescue (see [BaseConfig.observePreservingErrors]):
     * an unreadable store THROWS instead of reading as "no identity". [observe] completes
     * after such a read; collect this with a retry (`retryReadErrors`) for a subscription
     * that must survive a transient failure and fail closed while it lasts.
     */
    fun observePreservingErrors(): Flow<BlockchainIdentityData> = dataPreservingErrors.map(::identityDataFrom)

    suspend fun loadBase() : BlockchainIdentityBaseData {
        return identityBaseData.first()
    }

    fun observeBase() : Flow<BlockchainIdentityBaseData> {
        return identityBaseData
    }

    private suspend fun saveIdentityPrefs(blockchainIdentityData: BlockchainIdentityData) {
        // the creation state first, on its own, as before: a failed record write still records it
        updateCreationState(blockchainIdentityData.creationState, blockchainIdentityData.creationStateErrorMessage)
        context.dataStore.edit { prefs -> writeIdentityPrefs(prefs, blockchainIdentityData) }
    }

    /**
     * Writes [blockchainIdentityData] only while the stored record still has the [expected] identity,
     * name, creation state and error, checked inside the same edit as the write. DataStore edits are
     * serialized, so a name-only retry ([beginNameOnlyRetry], [failNameOnlyRetry]) either lands before
     * the check (and the write is skipped) or after the write. Returns true when it wrote.
     */
    suspend fun insertIfUnchanged(blockchainIdentityData: BlockchainIdentityData, expected: IdentityRecordKey): Boolean {
        var written = false
        context.dataStore.edit { prefs ->
            val stored = IdentityRecordKey(
                prefs[IDENTITY_ID],
                prefs[USERNAME],
                IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: IdentityCreationState.NONE.name),
                prefs[CREATION_STATE_ERROR_MESSAGE]
            )
            if (stored.creationState != IdentityCreationState.NONE && stored == expected) {
                writeIdentityPrefs(prefs, blockchainIdentityData)
                written = true
            }
        }
        return written
    }

    private fun writeIdentityPrefs(prefs: MutablePreferences, blockchainIdentityData: BlockchainIdentityData) {
        prefs[CREATION_STATE] = blockchainIdentityData.creationState.name
        val errorMessage = blockchainIdentityData.creationStateErrorMessage
        if (errorMessage == null) prefs.remove(CREATION_STATE_ERROR_MESSAGE) else prefs[CREATION_STATE_ERROR_MESSAGE] = errorMessage
        blockchainIdentityData.username?.let { prefs[USERNAME] = it }
        blockchainIdentityData.usernameSecondary?.let { prefs[USERNAME_SECONDARY] = it }
        blockchainIdentityData.userId?.let { prefs[IDENTITY_ID] = it }
        prefs[RESTORING] = blockchainIdentityData.restoring
        blockchainIdentityData.creditFundingTxId?.let { prefs[ASSET_LOCK_TXID] = it.toString() }
        // the loaded blob unchanged unless the identity was read or assigned; see identityHexToStore
        blockchainIdentityData.identityHexToStore()?.let { prefs[IDENTITY] = it }
        prefs[USING_INVITE] = blockchainIdentityData.usingInvite
        blockchainIdentityData.invite?.let { prefs[INVITE_LINK] = it.link.toString() }
        blockchainIdentityData.registrationStatus?.let { prefs[IDENTITY_REGISTRATION_STATUS] = it.name }
        blockchainIdentityData.usernameStatus?.let { prefs[USERNAME_REGISTRATION_STATUS] = it.name }
        blockchainIdentityData.usernameSecondaryStatus?.let { prefs[USERNAME_SECONDARY_REGISTRATION_STATUS] = it.name }
        blockchainIdentityData.creditBalance?.let { prefs[BALANCE] = it.value }
        blockchainIdentityData.usernameRequested?.let { prefs[USERNAME_REQUESTED] = it.name}
        blockchainIdentityData.verificationLink?.let { prefs[REQUESTED_USERNAME_LINK] = it }
        blockchainIdentityData.votingPeriodStart?.let { prefs[VOTING_PERIOD_START] = it }
        blockchainIdentityData.cancelledVerificationLink?.let { prefs[CANCELED_REQUESTED_USERNAME_LINK] = it }
    }

    private suspend fun saveIdentityBasePrefs(blockchainIdentityBaseData: BlockchainIdentityBaseData) {
        updateCreationState(blockchainIdentityBaseData.creationState, blockchainIdentityBaseData.creationStateErrorMessage)
        context.dataStore.edit { prefs ->
            blockchainIdentityBaseData.username?.let { prefs[USERNAME] = it }
            blockchainIdentityBaseData.userId?.let { prefs[IDENTITY_ID] = it }
            prefs[RESTORING] = blockchainIdentityBaseData.restoring
            blockchainIdentityBaseData.creditFundingTxId?.let { prefs[ASSET_LOCK_TXID] = it.toString() }
            prefs[USING_INVITE] = blockchainIdentityBaseData.usingInvite
            blockchainIdentityBaseData.invite?.let { prefs[INVITE_LINK] = it.link.toString() }
            blockchainIdentityBaseData.usernameRequested?.let { prefs[USERNAME_REQUESTED] = it.name}
            blockchainIdentityBaseData.verificationLink?.let { prefs[REQUESTED_USERNAME_LINK] = it }
            blockchainIdentityBaseData.votingPeriodStart?.let { prefs[VOTING_PERIOD_START] = it }
            blockchainIdentityBaseData.cancelledVerificationLink?.let { prefs[CANCELED_REQUESTED_USERNAME_LINK] = it }
        }
    }

    suspend fun insert(blockchainIdentityData: BlockchainIdentityData) {
        saveIdentityPrefs(blockchainIdentityData)
    }

    suspend fun insert(blockchainIdentityBaseData: BlockchainIdentityBaseData) {
        saveIdentityBasePrefs(blockchainIdentityBaseData)
    }

    suspend fun updateCreationState(state: IdentityCreationState, creationStateErrorMessage: String?) {
        context.dataStore.edit { prefs ->
            prefs[CREATION_STATE] = state.name
            if (creationStateErrorMessage == null) {
                prefs.remove(CREATION_STATE_ERROR_MESSAGE)
            } else {
                prefs[CREATION_STATE_ERROR_MESSAGE] = creationStateErrorMessage
            }
        }
    }

    /** Strict: an unreadable store throws, never reads as "nothing requested". */
    override suspend fun requestedNames(): RequestedNameContext? = requestedNamesIn(readStrict())

    private fun requestedNamesIn(prefs: Preferences): RequestedNameContext? {
        val identityId = prefs[REQUESTED_NAMES_IDENTITY_ID] ?: return null
        val username = prefs[REQUESTED_NAMES_USERNAME] ?: return null
        return RequestedNameContext(identityId, username, prefs[REQUESTED_NAMES_USERNAME_SECONDARY])
    }

    override suspend fun recordRequestedNames(request: RequestedNameContext) {
        context.dataStore.edit { prefs -> putRequestedNames(prefs, request) }
    }

    override suspend fun beginNameOnlyRetry(request: RequestedNameContext) {
        context.dataStore.edit { prefs -> writeNameOnlyRetryStart(prefs, request) }
    }

    override suspend fun pendingNameOnlyRetry(): PendingNameOnlyRetry? {
        // one snapshot: the mark, the names and the record's state from the same read
        val prefs = data.first()
        if (prefs[NAME_ONLY_RETRY_PENDING] != true) return null
        val request = requestedNamesIn(prefs) ?: return null
        return PendingNameOnlyRetry(
            request,
            IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: IdentityCreationState.NONE.name),
            prefs[IDENTITY_ID],
            prefs[CREATION_STATE_ERROR_MESSAGE],
            prefs[USERNAME]
        )
    }

    override suspend fun failNameOnlyRetry(errorMessage: String) {
        context.dataStore.edit { prefs ->
            prefs[CREATION_STATE] = IdentityCreationState.USERNAME_REGISTERING.name
            prefs[CREATION_STATE_ERROR_MESSAGE] = errorMessage
            prefs.remove(NAME_ONLY_RETRY_PENDING)
        }
    }

    override suspend fun finishNameOnlyRetry() {
        context.dataStore.edit { prefs -> prefs.remove(NAME_ONLY_RETRY_PENDING) }
    }

    private fun verifyObligationIn(prefs: Preferences): VerifyLinkObligation? {
        val identityId = prefs[VERIFY_LINK_IDENTITY_ID] ?: return null
        val label = prefs[VERIFY_LINK_LABEL] ?: return null
        val link = prefs[VERIFY_LINK_URL] ?: return null
        return VerifyLinkObligation(identityId, label, link, prefs[VERIFY_LINK_ATTEMPT_AT], prefs[VERIFY_LINK_UNCERTAIN] ?: false)
    }

    override suspend fun recordVerifyObligation(identityIdBase58: String, label: String, link: String) {
        val recorded = VerifyLinkObligation(identityIdBase58, label, link)
        context.dataStore.edit { prefs ->
            if (verifyObligationIn(prefs)?.sameRequest(recorded) == true) return@edit
            prefs[VERIFY_LINK_IDENTITY_ID] = identityIdBase58
            prefs[VERIFY_LINK_LABEL] = label
            prefs[VERIFY_LINK_URL] = link
            prefs.remove(VERIFY_LINK_ATTEMPT_AT)
            prefs.remove(VERIFY_LINK_UNCERTAIN)
        }
    }

    override suspend fun verifyObligation(): VerifyLinkObligation? = verifyObligationIn(readStrict())

    override suspend fun markVerifyAttempt(expected: VerifyLinkObligation, atMs: Long): Boolean {
        var applied = false
        context.dataStore.edit { prefs ->
            applied = false
            if (verifyObligationIn(prefs)?.sameRequest(expected) != true) return@edit
            prefs[VERIFY_LINK_ATTEMPT_AT] = atMs
            prefs.remove(VERIFY_LINK_UNCERTAIN)
            applied = true
        }
        return applied
    }

    override suspend fun markVerifyUncertain(identityIdBase58: String, label: String, atMs: Long) {
        context.dataStore.edit { prefs ->
            val pending = verifyObligationIn(prefs) ?: return@edit
            if (pending.identityIdBase58 != identityIdBase58 ||
                pending.normalizedLabel != Names.normalizeString(label)
            ) {
                return@edit
            }
            prefs[VERIFY_LINK_ATTEMPT_AT] = atMs
            prefs[VERIFY_LINK_UNCERTAIN] = true
        }
    }

    override suspend fun clearVerifyObligation(expected: VerifyLinkObligation) {
        context.dataStore.edit { prefs ->
            if (verifyObligationIn(prefs)?.sameRequest(expected) != true) return@edit
            prefs.remove(VERIFY_LINK_IDENTITY_ID)
            prefs.remove(VERIFY_LINK_LABEL)
            prefs.remove(VERIFY_LINK_URL)
            prefs.remove(VERIFY_LINK_ATTEMPT_AT)
            prefs.remove(VERIFY_LINK_UNCERTAIN)
        }
    }

    override suspend fun settleVerifyObligation(expected: VerifyLinkObligation) {
        context.dataStore.edit { prefs ->
            if (verifyObligationIn(prefs)?.sameRequest(expected) != true) return@edit
            prefs.remove(VERIFY_LINK_IDENTITY_ID)
            prefs.remove(VERIFY_LINK_LABEL)
            prefs.remove(VERIFY_LINK_URL)
            prefs.remove(VERIFY_LINK_ATTEMPT_AT)
            prefs.remove(VERIFY_LINK_UNCERTAIN)
            prefs[VERIFY_LINK_SETTLED_IDENTITY_ID] = expected.identityIdBase58
            prefs[VERIFY_LINK_SETTLED_LABEL] = expected.label
            prefs[VERIFY_LINK_SETTLED_URL] = expected.link
        }
    }

    override suspend fun settledVerifyRequest(): VerifyLinkObligation? {
        val prefs = readStrict()
        val identityId = prefs[VERIFY_LINK_SETTLED_IDENTITY_ID] ?: return null
        val label = prefs[VERIFY_LINK_SETTLED_LABEL] ?: return null
        val link = prefs[VERIFY_LINK_SETTLED_URL] ?: return null
        return VerifyLinkObligation(identityId, label, link)
    }

    /** The fields the verification-link reconcile reads from the identity record, from one strict read. */
    suspend fun verifyLinkRecord(): VerifyLinkRecord {
        val prefs = readStrict()
        return VerifyLinkRecord(
            identityId = prefs[IDENTITY_ID],
            username = prefs[USERNAME],
            link = prefs[REQUESTED_USERNAME_LINK],
            creationState = IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: IdentityCreationState.NONE.name),
            errorMessage = prefs[CREATION_STATE_ERROR_MESSAGE],
            usernameRequested = prefs[USERNAME_REQUESTED]?.let { UsernameRequestStatus.valueOf(it) }
        )
    }

    data class VerifyLinkRecord(
        val identityId: String?,
        val username: String?,
        val link: String?,
        val creationState: IdentityCreationState,
        val errorMessage: String?,
        val usernameRequested: UsernameRequestStatus?
    )

    /** A snapshot of the store that THROWS on a failed read, unlike [data] (which reads as empty). */
    internal open suspend fun readStrict(): Preferences = context.dataStore.data.first()

    /** The fields the identity-creation retry routes on, all from one read; see [retryRouting]. */
    data class RetryRouting(
        val errorMessage: String?,
        val identityId: String?,
        val username: String?,
        val usernameSecondary: String?,
        val restoring: Boolean,
        val usingInvite: Boolean
    )

    /**
     * Every field the More screen's retry routes on, from ONE strict read ([readStrict]): an
     * unreadable store throws instead of reading as "no error, not restoring, no invite", which
     * would send a name-only retry's error to CreateIdentityService. Callers refuse on the throw.
     */
    open suspend fun retryRouting(): RetryRouting {
        val prefs = readStrict()
        return RetryRouting(
            errorMessage = prefs[CREATION_STATE_ERROR_MESSAGE],
            identityId = prefs[IDENTITY_ID],
            username = prefs[USERNAME],
            usernameSecondary = prefs[USERNAME_SECONDARY],
            restoring = prefs[RESTORING] ?: false,
            usingInvite = prefs[USING_INVITE] ?: false
        )
    }

    /**
     * The record a recovery of [identityIdBase58] starts from; see [recoverySeedRecord]. The
     * record and the requested names come from one strict read: an unreadable store throws, so
     * the recovery fails and is retried, instead of reading as a fresh restore (an empty record,
     * whose walk lets the recovered names replace the requested ones).
     */
    suspend fun loadRecoverySeed(identityIdBase58: String, fromCreation: Boolean): BlockchainIdentityData? {
        val prefs = readStrict()
        val record = identityDataFrom(prefs).takeIf { it.creationState != IdentityCreationState.NONE }
        return recoverySeedRecord(record, requestedNamesIn(prefs), identityIdBase58, fromCreation)
    }

    suspend fun clear() {
        log.info("clearing data")
        clearAll()
    }

    /**
     * Clears the store only while the stored record still has the [expected] identity, name,
     * creation state and error, checked inside the same edit as the clear (as [insertIfUnchanged]
     * does for writes). A retry that reset the error first makes this a no-op. Returns true when
     * it cleared.
     */
    suspend fun clearIfUnchanged(expected: IdentityRecordKey): Boolean {
        var cleared = false
        context.dataStore.edit { prefs ->
            val stored = IdentityRecordKey(
                prefs[IDENTITY_ID],
                prefs[USERNAME],
                IdentityCreationState.valueOf(prefs[CREATION_STATE] ?: IdentityCreationState.NONE.name),
                prefs[CREATION_STATE_ERROR_MESSAGE]
            )
            if (stored.creationState != IdentityCreationState.NONE && stored == expected) {
                prefs.clear()
                cleared = true
            }
        }
        return cleared
    }
}
