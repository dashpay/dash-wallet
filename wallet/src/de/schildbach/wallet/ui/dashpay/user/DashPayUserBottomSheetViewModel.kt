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

package de.schildbach.wallet.ui.dashpay.user

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import de.schildbach.wallet.data.CreditBalanceInfo
import de.schildbach.wallet.data.NotificationItem
import de.schildbach.wallet.data.NotificationItemContact
import de.schildbach.wallet.data.NotificationItemPayment
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.data.UsernameSortOrderBy
import de.schildbach.wallet.database.dao.BlockchainStateDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.livedata.Resource
import de.schildbach.wallet.service.DashSystemService
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.safeErrorSummary
import de.schildbach.wallet.ui.compose_views.avatarHashKey
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceGate
import de.schildbach.wallet.ui.payments.contact.shieldedPrecheck
import de.schildbach.wallet.ui.dashpay.work.SendContactRequestOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import javax.inject.Inject

enum class NotificationFilter {
    ALL,
    RECEIVED,
    SENT
}

data class DashPayUserBottomSheetUIState(
    val userData: UsernameSearchResult? = null,
    val sendContactRequestState: Resource<Pair<String, String>>? = null,
    val notifications: List<NotificationItem> = emptyList(),
    val filter: NotificationFilter = NotificationFilter.ALL,
    val networkError: Boolean = false,
    val creditCheck: DashPayUserBottomSheetViewModel.CreditCheckResult? = null,
    /**
     * MO-1245: what the read of this user's profile on Platform found about a shielded address,
     * made when the sheet opens and only while pay choices are on ([ContactPayChoiceGate]).
     * Nothing is stored.
     */
    val shieldedAddressRead: ShieldedAddressRead = ShieldedAddressRead.NOT_READ,
    /** Whether this wallet has an identity; a payer without one cannot send a contact request. */
    val hasIdentity: Boolean = true,
    /**
     * MO-1244: this user's profile as read from Platform while the sheet is open, or null when
     * the read has not answered, failed, or found no profile. Already applied to [userData] and
     * [notifications] ([withPlatformProfile]); kept in this state so that every later refresh of
     * [userData] applies it again in the same atomic update. Display only, never stored.
     */
    val platformProfile: DashPayProfile? = null,
    /**
     * The content of the avatar hash in [userData], set with it ([withUserData]).
     * [DashPayProfile.equals] ignores the hash, so without this a picture replaced at the same URL
     * would make an equal state, which the flow and Compose drop.
     */
    val avatarHashKey: String? = null
) {
    /** This state showing [userData]; the only way to change it, so [avatarHashKey] follows. */
    fun withUserData(userData: UsernameSearchResult?): DashPayUserBottomSheetUIState =
        copy(userData = userData, avatarHashKey = avatarHashKey(userData?.dashPayProfile?.avatarHash))
}

/** What the profile sheet's read of a user's profile found about a shielded address (MO-1245). */
enum class ShieldedAddressRead {
    /** Pay choices are off, or the read has not answered yet. */
    NOT_READ,

    /** The profile publishes a valid shielded address. */
    PUBLISHED,

    /** Platform answered: no profile, or no valid shielded address. */
    NOT_PUBLISHED,

    /** The read failed or timed out: unknown, never "no address". */
    FAILED
}

/**
 * Whether the profile sheet shows Pay (MO-1245): for a contact — the wallet holds their request,
 * the Core payment's rule — as before. For anyone else, once the read answered, unless it
 * definitively found no valid shielded address: a failed read shows Pay too, since the choice
 * re-checks when it opens and offers Check again, and never claims "no address" on a failure.
 * Hidden while the read is in flight (or pay choices are off).
 */
internal fun showsPay(userData: UsernameSearchResult, read: ShieldedAddressRead): Boolean =
    userData.requestReceived || read == ShieldedAddressRead.PUBLISHED || read == ShieldedAddressRead.FAILED

@HiltViewModel
class DashPayUserBottomSheetViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    val platformSyncService: PlatformSyncService,
    private val analytics: AnalyticsService,
    val platformRepo: PlatformRepo,
    val identityRepository: IdentityRepository,
    private val dashSystemService: DashSystemService,
    private val walletData: WalletData,
    private val blockchainStateDao: BlockchainStateDao,
    private val txDisplayCacheDao: TxDisplayCacheDao,
    private val displayCacheRefreshBus: DisplayCacheRefreshBus,
    private val contactPayChoiceGate: ContactPayChoiceGate,
    private val sdkProfileQueries: SdkProfileQueries,
    private val externalSendService: ExternalSendService
) : ViewModel() {

    companion object {
        private val log = LoggerFactory.getLogger(DashPayUserBottomSheetViewModel::class.java)
    }

    sealed class CreditCheckResult {
        object Loading : CreditCheckResult()
        object Error : CreditCheckResult()
        data class Insufficient(val empty: Boolean) : CreditCheckResult()
        object Sufficient : CreditCheckResult()
    }

    enum class CreditCheckOutcome {
        ShowError,
        ShowWarningEmpty,
        ShowWarningLow,
        Proceed
    }

    private var contactRequestStatusJob: Job? = null
    private var initialized = false

    /**
     * The identity the sheet opened with (MO-1245). A username can move to another identity while
     * the sheet is open; every refresh for another identity is ignored, so the header, the
     * shielded-address read and Pay all stay on the user that was picked.
     */
    @Volatile
    private var pinnedUserId: String? = null

    /** The Platform read of the profile made when the sheet opened ([readPlatformProfile]). */
    private var openingProfileRead: Deferred<OwnProfileRead?>? = null

    private val _uiState = MutableStateFlow(DashPayUserBottomSheetUIState())
    val uiState: StateFlow<DashPayUserBottomSheetUIState> = _uiState.asStateFlow()

    // Source-of-truth raw notifications; the displayed `uiState.notifications` is this
    // list filtered through `uiState.filter`. Stored separately so the filter can
    // re-apply without re-fetching DB contacts.
    private val rawNotifications = MutableStateFlow<List<NotificationItem>>(emptyList())

    init {
        blockchainStateDao.observeState()
            .onEach { state ->
                val networkError = state?.impediments?.contains(BlockchainState.Impediment.NETWORK) == true
                _uiState.update { it.copy(networkError = networkError) }
            }
            .catch { ex -> log.error("error observing blockchain state", ex) }
            .launchIn(viewModelScope)

        combine(
            rawNotifications,
            _uiState.map { it.filter to it.platformProfile }.distinctUntilChanged()
        ) { raw, (filter, platformProfile) ->
            applyFilter(raw, filter).map { it.withPlatformProfile(platformProfile) }
        }
            .onEach { filtered -> _uiState.update { it.copy(notifications = filtered) } }
            .launchIn(viewModelScope)
    }

    fun setFilter(filter: NotificationFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    /** True if [tx] sends value out of this wallet. Used by the activity-row icon picker. */
    fun isSentTransaction(tx: org.bitcoinj.core.Transaction): Boolean =
        tx.getValue(walletData.transactionBag).signum() < 0

    /** Net value of [tx] from this wallet's perspective (negative for sends). Used for row amounts. */
    fun getTransactionValue(tx: org.bitcoinj.core.Transaction): org.bitcoinj.core.Coin =
        tx.getValue(walletData.transactionBag)

    /**
     * Direction of a contact row, mirroring the title/icon logic in the bottom sheet: a sent
     * request (or our own acceptance for an established contact) is "sent", an inbound request
     * (or their acceptance) is "received".
     */
    private fun isSentContact(result: UsernameSearchResult): Boolean = when (result.type) {
        UsernameSearchResult.Type.REQUEST_SENT -> true
        UsernameSearchResult.Type.REQUEST_RECEIVED -> false
        UsernameSearchResult.Type.CONTACT_ESTABLISHED ->
            (result.toContactRequest?.timestamp ?: 0L) > (result.fromContactRequest?.timestamp ?: 0L)
        else -> false
    }

    private fun applyFilter(items: List<NotificationItem>, filter: NotificationFilter): List<NotificationItem> {
        if (filter == NotificationFilter.ALL) return items
        val bag = walletData.transactionBag
        return items.filter { item ->
            when (item) {
                is NotificationItemPayment -> {
                    val tx = item.tx
                    val corrected = item.correctedDisplay
                    // Same precedence as the row renderer: the display-cache row wins on direction,
                    // and it is the ONLY source for an SDK-owned payment that has no dashj tx —
                    // which would otherwise be dropped by every non-ALL filter.
                    val sent = when {
                        corrected != null -> corrected.valueSatoshis < 0
                        tx != null -> tx.getValue(bag).signum() < 0
                        else -> return@filter false
                    }
                    val isInternal = tx?.purpose == org.bitcoinj.core.Transaction.Purpose.KEY_ROTATION
                    when (filter) {
                        NotificationFilter.RECEIVED -> !sent && !isInternal
                        NotificationFilter.SENT -> sent && !isInternal
                        else -> true
                    }
                }
                is NotificationItemContact -> {
                    val sent = isSentContact(item.usernameSearchResult)
                    when (filter) {
                        NotificationFilter.RECEIVED -> !sent
                        NotificationFilter.SENT -> sent
                        else -> true
                    }
                }
                else -> true
            }
        }
    }

    fun initUserData(userData: UsernameSearchResult) {
        if (initialized) return
        initialized = true
        pinnedUserId = userData.dashPayProfile.userId

        _uiState.update { it.withUserData(userData) }
        observeContactNotifications(userData.dashPayProfile)
        observeHasIdentity()
        // Started before the pay read, which joins it.
        openingProfileRead = viewModelScope.async { readPlatformProfile(userData.dashPayProfile.userId) }
        viewModelScope.launch { readShieldedPay(userData.dashPayProfile.userId) }

        viewModelScope.launch {
            platformRepo.addOrUpdateDashPayProfile(userData.dashPayProfile)
            val username = userData.dashPayProfile.username

            if (userData.toContactRequest == null && userData.fromContactRequest == null) {
                try {
                    platformRepo.getLocalUserDataByUsername(username)?.let { fresh ->
                        log.info("obtained local user data")
                        _uiState.update { state -> refreshPinned(state, fresh) }
                    }
                } catch (ex: Exception) {
                    // The sheet names whom a private payment paid: class names only, a message may
                    // carry the username or the identity id.
                    log.error("failed to obtain local user data ({})", safeErrorSummary(ex))
                }
            }

            try {
                identityRepository.getUser(username).firstOrNull()?.let { fresh ->
                    _uiState.update { state -> refreshPinned(state, fresh) }
                }
            } catch (ex: Exception) {
                log.error("Failed to load Profile ({})", safeErrorSummary(ex))
            }

            if (SendContactRequestOperation.hasActiveOperation(context, userData.dashPayProfile.userId)) {
                initContactRequestStatusObservation(userData.dashPayProfile.userId)
            }
        }
    }

    /**
     * The profile of [userId] as Platform has it now, read through the SDK alone (bounded), and
     * shown ([showPlatformProfile]). Throws on every failure, which leaves the header to the
     * other sources.
     */
    private suspend fun readPlatformProfile(userId: String): OwnProfileRead? {
        val read = try {
            withContext(Dispatchers.IO) { sdkProfileQueries.currentProfile(userId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("profile read from Platform failed: {}", e.javaClass.simpleName)
            throw e
        } catch (e: LinkageError) {
            log.warn("profile read from Platform: SDK native library unavailable")
            throw e
        }
        if (read != null) showPlatformProfile(read)
        return read
    }

    /**
     * Shows [read] in the header (MO-1244): its display name, public message and avatar, cleared
     * ones included, win over every other source for as long as the sheet is open
     * ([withPlatformProfile]). A profile that cannot be decoded is ignored, as a failed read.
     */
    private fun showPlatformProfile(read: OwnProfileRead) {
        val profile = try {
            DashPayProfile.fromDocument(read.document, username = "")
        } catch (e: Exception) {
            log.warn("the profile read from Platform cannot be decoded: {}", e.javaClass.simpleName)
            return
        }
        _uiState.update { state ->
            state.copy(platformProfile = profile).withUserData(state.userData?.withPlatformProfile(profile))
        }
    }

    /**
     * Whether a non-contact can be paid privately (MO-1245): their profile, read from Platform
     * through the SDK alone (bounded), publishes a valid shielded address. Read only — nothing is
     * stored. The read follows the pay-choice gate ([ContactPayChoiceGate.observeEnabled]) through
     * [shieldedAddressReads]: it runs once pay choices are on, even if they turn on (or a failed
     * flag read recovers) while the sheet is open. Off leaves
     * [DashPayUserBottomSheetUIState.shieldedAddressRead] NOT_READ; a failed read is FAILED (Pay
     * shows, and the choice re-checks), never NOT_PUBLISHED.
     */
    private suspend fun readShieldedPay(userId: String) {
        shieldedAddressReads(contactPayChoiceGate.observeEnabled()) { readShieldedAddress(userId) }
            .collect { read -> _uiState.update { it.copy(shieldedAddressRead = read) } }
    }

    /**
     * [DashPayUserBottomSheetUIState.hasIdentity], live: the identity record read error-preserving
     * ([ExternalSendService.observeHasIdentity]), so an unreadable record is unknown — today's
     * contact-request button stays — never "no identity", and the sheet follows the record as it
     * recovers or the identity is registered while it is open.
     */
    private fun observeHasIdentity() {
        contactRequestAllowed(externalSendService.observeHasIdentity())
            .onEach { has -> _uiState.update { it.copy(hasIdentity = has) } }
            .launchIn(viewModelScope)
    }

    /**
     * Joins the read made when the sheet opened while it is still running. Once that one has
     * ended (pay choices turned on later), the profile is read again: an old answer or failure
     * must not decide Pay.
     */
    private suspend fun readShieldedAddress(userId: String): ShieldedAddressRead = shieldedAddressReadOf {
        val running = openingProfileRead?.takeIf { it.isActive }
        if (running != null) running.await() else readPlatformProfile(userId)
    }

    fun sendContactRequest() {
        val userData = _uiState.value.userData ?: throw IllegalStateException("No user data")
        // Mirror the legacy DashPayUserActivity / fragment analytics: accepting an inbound
        // request and sending a brand-new one are distinct user actions.
        val event = if (userData.type == UsernameSearchResult.Type.REQUEST_RECEIVED) {
            AnalyticsConstants.UsersContacts.ACCEPT_REQUEST
        } else {
            AnalyticsConstants.UsersContacts.SEND_REQUEST
        }
        analytics.logEvent(event, mapOf())
        SendContactRequestOperation(context)
            .create(userData.dashPayProfile.userId)
            .enqueue()

        initContactRequestStatusObservation(userData.dashPayProfile.userId)
    }

    private fun initContactRequestStatusObservation(userId: String) {
        contactRequestStatusJob?.cancel()
        contactRequestStatusJob = SendContactRequestOperation.operationStatus(
            context, userId, analytics
        ).onEach { resource ->
            _uiState.update { it.copy(sendContactRequestState = resource) }
        }.launchIn(viewModelScope)
    }

    suspend fun hasEnoughCredits(): CreditBalanceInfo? {
        return identityRepository.getIdentityBalance()
    }

    fun getChainLockBlockHeight(): Int {
        return dashSystemService.system.chainLockHandler.bestChainLockBlockHeight
    }

    suspend fun checkCreditsAndSend(): CreditCheckOutcome {
        _uiState.update { it.copy(creditCheck = CreditCheckResult.Loading) }
        val enough = hasEnoughCredits()
        return if (enough == null) {
            _uiState.update { it.copy(creditCheck = CreditCheckResult.Error) }
            CreditCheckOutcome.ShowError
        } else {
            val isEmpty = enough.isBalanceEmpty()
            val shouldWarn = enough.isBalanceWarning()
            when {
                isEmpty -> {
                    _uiState.update { it.copy(creditCheck = CreditCheckResult.Insufficient(true)) }
                    CreditCheckOutcome.ShowWarningEmpty
                }
                shouldWarn -> {
                    _uiState.update { it.copy(creditCheck = CreditCheckResult.Insufficient(false)) }
                    CreditCheckOutcome.ShowWarningLow
                }
                else -> {
                    _uiState.update { it.copy(creditCheck = CreditCheckResult.Sufficient) }
                    CreditCheckOutcome.Proceed
                }
            }
        }
    }

    fun resetCreditCheck() {
        _uiState.update { it.copy(creditCheck = null) }
    }

    private fun observeContactNotifications(dashPayProfile: DashPayProfile) {
        contactActivityTriggers(
            contacts = identityRepository.observeContacts(
                dashPayProfile.username,
                UsernameSortOrderBy.DATE_ADDED,
                true
            ),
            walletChanges = walletData.observeMostRecentTransaction(),
            cacheRows = txDisplayCacheDao.observeByContactUserId(dashPayProfile.userId),
            refreshes = displayCacheRefreshBus.changes
        ).map { contacts ->
            // Re-read the corrected rows FRESH on every trigger rather than trusting the reactive
            // snapshot, so a late Room invalidation still lands. Catch INSIDE the map: an exception
            // reaching the terminal catch below would COMPLETE the flow and permanently freeze the
            // list until the sheet is reopened.
            val correctedRows = txDisplayCacheDao.getByContactUserId(dashPayProfile.userId)
            try {
                toNotificationItems(dashPayProfile.userId, contacts, correctedRows)
            } catch (ex: Exception) {
                log.error("error building contact notification items", ex)
                rawNotifications.value
            }
        }
            .onEach { results -> rawNotifications.value = results }
            .catch { ex ->
                log.error("error while observing contact requests", ex)
            }
            .launchIn(viewModelScope)
    }

    /**
     * Platform sometimes returns a partial DashPayProfile (e.g. with an empty avatarUrl) even
     * though the local DB and contact-request flow have richer data. Wholesale replacing
     * `_uiState.userData` with such a partial profile makes the header avatar revert to the
     * placeholder mid-session. Preserve non-empty fields from the current profile. The profile
     * read from Platform, once there is one, wins over both ([withPlatformProfile]).
     */
    private fun refreshPinned(
        state: DashPayUserBottomSheetUIState,
        fresh: UsernameSearchResult
    ): DashPayUserBottomSheetUIState = state.withUserData(
        pinnedRefresh(pinnedUserId, state.userData, fresh, ::mergePreservingProfileFields)
            ?.withPlatformProfile(state.platformProfile)
    )

    private fun mergePreservingProfileFields(
        current: UsernameSearchResult?,
        fresh: UsernameSearchResult
    ): UsernameSearchResult {
        if (current == null) return fresh
        val currentProfile = current.dashPayProfile
        val freshProfile = fresh.dashPayProfile
        val mergedProfile = freshProfile.copy(
            displayName = freshProfile.displayName.ifEmpty { currentProfile.displayName },
            publicMessage = freshProfile.publicMessage.ifEmpty { currentProfile.publicMessage },
            avatarUrl = freshProfile.avatarUrl.ifEmpty { currentProfile.avatarUrl },
            avatarHash = freshProfile.avatarHash ?: currentProfile.avatarHash,
            avatarFingerprint = freshProfile.avatarFingerprint ?: currentProfile.avatarFingerprint
        )
        return fresh.copy(dashPayProfile = mergedProfile)
    }

    suspend fun toNotificationItems(
        userId: String,
        contactRequests: List<UsernameSearchResult>,
        correctedRows: List<TxDisplayCacheEntry>
    ): List<NotificationItem> {
        return withContext(Dispatchers.IO) {
            val results = arrayListOf<NotificationItem>()
            var accountReference = 0
            contactRequests.filter { cr ->
                cr.dashPayProfile.userId == userId
            }.forEach {
                val current = _uiState.value.userData
                // Refresh _userData when type changes OR when the profile differs (e.g. the
                // initial search result had no avatarUrl but the DB now does). Without the
                // profile-diff check, the header stays on the stale initial profile while
                // the notification rows render the fresh DB-backed one. Merge rather than
                // replace so a partial DB profile (e.g. empty avatarUrl) can't revert the
                // header avatar that initUserData already resolved — same guarantee as the
                // platform/identity refreshes above.
                if (current == null || it.type != current.type || it.dashPayProfile != current.dashPayProfile) {
                    _uiState.update { state -> refreshPinned(state, it) }
                }

                if (it.type == UsernameSearchResult.Type.REQUEST_RECEIVED) {
                    results.add(NotificationItemContact(it, true))
                    accountReference = it.fromContactRequest!!.accountReference
                } else {
                    results.add(NotificationItemContact(it))
                }
                if (it.type == UsernameSearchResult.Type.CONTACT_ESTABLISHED) {
                    val incoming = (it.toContactRequest!!.timestamp > it.fromContactRequest!!.timestamp)
                    val invitationItem =
                        if (incoming) it.copy(toContactRequest = null) else it.copy(fromContactRequest = null)
                    results.add(NotificationItemContact(invitationItem, isInvitationOfEstablished = true))
                    accountReference = it.fromContactRequest!!.accountReference
                }
            }

            // dashj-sourced contact txs. On a held/empty dashj wallet (post-cutover) or a transient
            // error this yields nothing — but the contact rows above and the SDK-only rows below
            // must STILL render, so fall through to an empty list instead of returning and
            // discarding the whole list.
            val txs = try {
                identityRepository.blockchainIdentity
                    ?.getContactTransactions(Identifier.from(userId), accountReference)
                    ?: emptyList()
            } catch (ex: Exception) {
                log.warn("getContactTransactions failed ({}); rendering SDK-sourced rows only", safeErrorSummary(ex))
                emptyList()
            }

            // When a tx_display_cache row exists it carries the authoritative direction, amount and
            // status — the dashj Transaction mis-reads an SDK-authored contact send (it sees only
            // the change). Absent (pre-cutover / non-SDK txs) → the row renders from dashj as before.
            val correctedById = correctedRows.associateBy { it.rowId }

            val dashjRowIds = HashSet<String>(txs.size)
            txs.forEach {
                val rowId = it.txId.toString().lowercase()
                dashjRowIds.add(rowId)
                results.add(NotificationItemPayment(it, correctedById[rowId]))
            }

            // Contact payments the SDK owns but never bridged into the held dashj wallet have no
            // dashj Transaction, so the loop above never emits them — this is every received
            // contact payment post-cutover. Render them from the cache entry alone. Deduped by
            // rowId so a tx present in both appears once, via the dashj-corrected path.
            correctedRows.forEach { entry ->
                if (entry.rowId !in dashjRowIds) {
                    results.add(NotificationItemPayment(correctedDisplay = entry))
                }
            }

            val sortedResults = results.sortedWith(
                compareByDescending { item: NotificationItem -> item.getDate() }.thenBy { item: NotificationItem -> item.getId() }
            )

            return@withContext sortedResults
        }
    }
}

/**
 * When a contact's activity list rebuilds: an emission of the latest [contacts] on every
 * change of any source. combine waits for EVERY source to emit once, so each source that can
 * stay silent is seeded and only the cached payment rows ([cacheRows], a Room query that
 * always answers) start the list:
 * - [contacts] waits for an identity with a username, so a wallet without one (it can still
 *   pay a username privately) would never see the payments it made; seeded with no contacts,
 *   and the real list merges in when it emits.
 * - [walletChanges] (the dashj wallet) stays silent post-cutover: that wallet is held and
 *   empty, received contact payments are SDK-owned and never bridged into it.
 * - [refreshes] (CutoverUiDataService's signal after every display-cache write, for a change
 *   Room's InvalidationTracker misses) fires only on writes.
 */
internal fun <C> contactActivityTriggers(
    contacts: Flow<List<C>>,
    walletChanges: Flow<*>,
    cacheRows: Flow<*>,
    refreshes: Flow<Unit>
): Flow<List<C>> = combine(
    contacts.onStart { emit(emptyList()) }.distinctUntilChanged(),
    walletChanges.map { }.onStart { emit(Unit) },
    cacheRows.distinctUntilChanged(),
    refreshes.onStart { emit(Unit) }
) { contacts, _, _, _ -> contacts }

/**
 * The header after a refresh [fresh] (a local or network lookup by username, a contact-list
 * emission): merged into [current] only when it is the [pinnedUserId] identity the sheet opened
 * with. A username that moved to another identity meanwhile returns someone else's data, which
 * is ignored, so the header and Pay never switch to a different identity.
 */
internal fun pinnedRefresh(
    pinnedUserId: String?,
    current: UsernameSearchResult?,
    fresh: UsernameSearchResult,
    merge: (UsernameSearchResult?, UsernameSearchResult) -> UsernameSearchResult
): UsernameSearchResult? =
    if (pinnedUserId != null && fresh.dashPayProfile.userId != pinnedUserId) current else merge(current, fresh)

/**
 * This user with the display name, public message and avatar of [platformProfile], the profile
 * read from Platform (MO-1244): a field it does not have is shown as cleared. Everything else
 * stays. Unchanged when there is no such profile, or it is another identity's.
 */
internal fun UsernameSearchResult.withPlatformProfile(platformProfile: DashPayProfile?): UsernameSearchResult =
    if (platformProfile == null || platformProfile.userId != dashPayProfile.userId) {
        this
    } else {
        copy(
            dashPayProfile = dashPayProfile.copy(
                displayName = platformProfile.displayName,
                publicMessage = platformProfile.publicMessage,
                avatarUrl = platformProfile.avatarUrl,
                avatarHash = platformProfile.avatarHash,
                avatarFingerprint = platformProfile.avatarFingerprint
            )
        )
    }

/** A contact row of the activity list names the user as the header does ([withPlatformProfile]). */
private fun NotificationItem.withPlatformProfile(platformProfile: DashPayProfile?): NotificationItem =
    if (platformProfile != null && this is NotificationItemContact) {
        NotificationItemContact(usernameSearchResult.withPlatformProfile(platformProfile), isInvitationOfEstablished)
    } else {
        this
    }

/**
 * Whether the profile sheet offers a contact request, from [hasIdentity] (null = the identity
 * record could not be read): only a definite "no identity" hides it; unknown keeps the button.
 */
internal fun contactRequestAllowed(hasIdentity: Flow<Boolean?>): Flow<Boolean> =
    hasIdentity.map { it != false }.distinctUntilChanged()

/**
 * The profile sheet's shielded-address state as the pay-choice gate [enabled] changes: NOT_READ
 * while it is off; when it turns on, the [read] (run once, the first time) and then its answer
 * whenever it is on again.
 */
internal fun shieldedAddressReads(
    enabled: Flow<Boolean>,
    read: suspend () -> ShieldedAddressRead
): Flow<ShieldedAddressRead> = flow {
    var answer: ShieldedAddressRead? = null
    enabled.distinctUntilChanged().collect { on ->
        if (!on) {
            emit(ShieldedAddressRead.NOT_READ)
        } else {
            emit(answer ?: read().also { answer = it })
        }
    }
}

/**
 * What a profile [read] says about a shielded address: PUBLISHED or NOT_PUBLISHED when Platform
 * answered, FAILED on any failure — an exception, or a [LinkageError] when the SDK's native
 * library cannot load (as `DashSdkServiceImpl.protocolVersionOrUnknown` handles it), which would
 * otherwise escape and crash. Cancellation is rethrown.
 */
internal suspend fun shieldedAddressReadOf(read: suspend () -> OwnProfileRead?): ShieldedAddressRead = try {
    if (shieldedPrecheck(read()) == null) ShieldedAddressRead.PUBLISHED else ShieldedAddressRead.NOT_PUBLISHED
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    LoggerFactory.getLogger(DashPayUserBottomSheetViewModel::class.java)
        .warn("profile read for Pay failed: {}", e.javaClass.simpleName)
    ShieldedAddressRead.FAILED
} catch (e: LinkageError) {
    LoggerFactory.getLogger(DashPayUserBottomSheetViewModel::class.java)
        .warn("profile read for Pay: SDK native library unavailable")
    ShieldedAddressRead.FAILED
}
