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

package de.schildbach.wallet.ui.payments.username

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.data.UsernameSortOrderBy
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.ResolvedUsername
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.payments.send.localContactOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** One username on the Send to username screen; a tap opens its pay choice. */
data class UsernameRow(val result: UsernameSearchResult) {
    val userId: String get() = result.dashPayProfile.userId
    val username: String get() = result.username
    val displayName: String get() = result.dashPayProfile.displayName
    val avatarUrl: String get() = result.dashPayProfile.avatarUrl
    val avatarHash: ByteArray? get() = result.dashPayProfile.avatarHash
}

/** The network part of a search: usernames on Platform that are not contacts. */
sealed interface NetworkResults {
    /** No query yet: only contacts show. */
    data object Idle : NetworkResults

    data object Loading : NetworkResults

    data class Loaded(val rows: List<UsernameRow>) : NetworkResults

    /** The search failed: never "no results"; offer a retry. */
    data object Error : NetworkResults
}

/**
 * @property query what the user typed.
 * @property contacts the contacts matching [query] (all of them while it is empty), and anyone
 * the search found whose request the wallet holds ([heldContactRow]).
 * @property network the other usernames matching [query].
 */
data class SendToUsernameUIState(
    val query: String = "",
    val contacts: List<UsernameRow> = emptyList(),
    val network: NetworkResults = NetworkResults.Idle
)

/** What the Send to username screen reads: the wallet's contacts and Platform's usernames. */
class SendToUsernameRepository @Inject constructor(
    private val identityRepository: IdentityRepository,
    private val identityConfig: BlockchainIdentityConfig,
    private val sdkUsernameQueries: SdkUsernameQueries,
    private val sdkProfileQueries: SdkProfileQueries,
    private val contactRequestDao: DashPayContactRequestDao,
    private val profileDao: DashPayProfileDao
) {
    /**
     * This wallet's identity id, or null without one. An unreadable identity record THROWS
     * ([BlockchainIdentityConfig.getPreservingErrors]) instead of reading as "no identity", so a
     * failed read is never searched as a wallet without one.
     */
    suspend fun ownIdentityId(): String? = withContext(Dispatchers.IO) {
        identityConfig.getPreservingErrors(BlockchainIdentityConfig.IDENTITY_ID)
    }

    /**
     * The contacts matching [query] (anyone whose request the wallet holds and whose profile is
     * cached; [contactRequests] has the others): none without an identity. Throws when the local
     * read fails.
     */
    suspend fun contacts(query: String): List<UsernameSearchResult> {
        val resource = identityRepository.searchContacts(query, UsernameSortOrderBy.USERNAME)
        if (resource.status != Status.SUCCESS) throw IllegalStateException("contacts could not be read")
        return resource.data.orEmpty()
    }

    /** Every contact request held, sent and received, profile cached or not. Throws when the read fails. */
    suspend fun contactRequests(): List<DashPayContactRequest> = contactRequestDao.loadAll()

    /**
     * Emits whenever this wallet's identity, the contact requests held or the cached profiles
     * change, so an identity or contacts restored after the screen opened show up. Not
     * [IdentityRepository.observeContacts]: it lists only contacts whose profile is cached, so a
     * request stored before its profile changes nothing there. A failed observation (a Room
     * error, or an unreadable identity record) COMPLETES this signal: the screen then shows its
     * contacts as unreadable, and Try again observes anew.
     */
    fun contactChanges(): Flow<Unit> =
        combine(
            identityConfig.observePreservingErrors(BlockchainIdentityConfig.IDENTITY_ID).distinctUntilChanged(),
            contactRequestDao.observeCount(),
            profileDao.observeCount()
        ) { _, _, _ -> }
            .catch { e -> log.warn("send to username: contact changes unobservable: {}", e.javaClass.simpleName) }

    /** Usernames starting with [query] on Platform ([SdkUsernameQueries.searchUsernames]); throws on failure. */
    suspend fun searchUsernames(query: String): List<ResolvedUsername> =
        withContext(Dispatchers.IO) { sdkUsernameQueries.searchUsernames(query, NETWORK_LIMIT) }

    /**
     * The profiles of [identityIds], for the rows' display names and avatars; empty when they
     * cannot be read or time out (the rows then show the username only, never an error).
     */
    suspend fun profiles(identityIds: List<String>): Map<String, DashPayProfile> {
        if (identityIds.isEmpty()) return emptyMap()
        return try {
            val documents = withContext(Dispatchers.IO) {
                sdkProfileQueries.getProfileDocumentsOrNull(identityIds.map { Identifier.from(it) })
            } ?: return emptyMap()
            documents.associate { it.ownerId.toString() to DashPayProfile.fromDocument(it, "") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("send to username: profiles unreadable: {}", e.javaClass.simpleName)
            emptyMap()
        } catch (e: LinkageError) {
            log.warn("send to username: SDK native library unavailable for profiles")
            emptyMap()
        }
    }

    companion object {
        private const val NETWORK_LIMIT = 50
        private val log = LoggerFactory.getLogger(SendToUsernameRepository::class.java)
    }
}

/**
 * The network rows for [found] usernames: one per identity (the first name found), never this
 * wallet's own identity ([ownIdentityId]) and never someone already listed as a contact
 * ([contactIds]), with the display name and avatar of [profiles] when known.
 */
internal fun networkRows(
    found: List<ResolvedUsername>,
    ownIdentityId: String?,
    contactIds: Set<String>,
    profiles: Map<String, DashPayProfile>
): List<UsernameRow> {
    val seen = HashSet<String>()
    return found.mapNotNull { name ->
        val id = name.identityId
        if (id == ownIdentityId || id in contactIds || !seen.add(id)) return@mapNotNull null
        val profile = profiles[id]?.copy(username = name.label) ?: DashPayProfile(id, name.label)
        UsernameRow(UsernameSearchResult(name.label, profile, null, null))
    }
}

/**
 * [row], a username found on the network, as the contact it names; null when they are not one. The
 * [requests] held decide, by the rule the pay choice and the Core payment go by ([localContactOf]),
 * so a contact whose profile is not cached is one too. They keep the name searched for and the
 * profile found.
 */
private suspend fun heldContactRow(row: UsernameRow, requests: List<DashPayContactRequest>): UsernameRow? =
    localContactOf(
        row.userId,
        row.username,
        cached = { null }, // the requests alone decide; the row has its profile
        requestsFrom = { userId -> requests.filter { it.userId == userId } },
        requestsTo = { userId -> requests.filter { it.toUserId == userId } }
    )?.let { UsernameRow(it.copy(dashPayProfile = row.result.dashPayProfile)) }

/** The contacts part of a search, as last read: [Read], or [Failed] when they could not be read. */
private sealed interface ContactsRead {
    /**
     * @property ownIdentityId this wallet's identity when the contacts were read.
     * @property rows the contacts matching the query, those with a cached profile.
     * @property requests every contact request held, to tell a contact among the usernames found.
     */
    data class Read(
        val ownIdentityId: String?,
        val rows: List<UsernameRow>,
        val requests: List<DashPayContactRequest>
    ) : ContactsRead {
        val ids: Set<String> = rows.mapTo(HashSet()) { it.userId }
    }

    data object Failed : ContactsRead
}

/**
 * Send → Send to username (MO-1245): contacts that match what the user types, then the other
 * usernames on Platform that match (through the SDK alone), with or without an identity —
 * without one there are no contacts. A row opens the pay choice. A failed search shows an
 * error with a retry, never an empty result.
 *
 * Two pipelines feed the state. The contacts are re-read on every query and whenever the
 * wallet's contacts change ([SendToUsernameRepository.contactChanges]); the network search runs
 * on the query (and a retry) only. The shown network rows are the last network result minus this
 * wallet's current identity and the current contacts, so a user who becomes a contact moves to the
 * contacts section without a new network search, and a contact sync never restarts the search or
 * flashes Loading.
 */
@HiltViewModel
class SendToUsernameViewModel @Inject constructor(
    private val repository: SendToUsernameRepository
) : ViewModel() {

    companion object {
        /** As the username search ([de.schildbach.wallet.ui.SearchUserFragment]): 500 ms after the last keystroke. */
        @VisibleForTesting
        internal const val DEBOUNCE_MS = 500L

        /** As the username search: Platform is searched from this many characters on. */
        @VisibleForTesting
        internal val MIN_NETWORK_QUERY_LENGTH: Int get() = Constants.USERNAME_MIN_LENGTH

        private val log = LoggerFactory.getLogger(SendToUsernameViewModel::class.java)
    }

    private val _uiState = MutableStateFlow(SendToUsernameUIState())
    val uiState: StateFlow<SendToUsernameUIState> = _uiState.asStateFlow()

    private val queries = MutableStateFlow("")
    private val retries = MutableStateFlow(0)

    /** The last contacts read for the current query; null until the first read. */
    private val contactsRead = MutableStateFlow<ContactsRead?>(null)

    /** The last network result for the current query, not yet partitioned against the contacts. */
    private val networkFound = MutableStateFlow<NetworkResults>(NetworkResults.Idle)

    init {
        // The contact observation restarts on every retry: once it ends (it fails, or the
        // identity read behind it does), the contacts are unreadable (an error with Try again)
        // until a retry observes them again, never silently stale.
        @OptIn(ExperimentalCoroutinesApi::class)
        val observingContacts = retries.flatMapLatest {
            repository.contactChanges()
                .map { true }
                .onStart { emit(true) }
                .onCompletion { cause -> if (cause == null) emit(false) }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        combine(queries, observingContacts) { query, observing -> query to observing }
            .mapLatest { (query, observing) ->
                contactsRead.value = if (observing) readContacts(query) else ContactsRead.Failed
            }
            .launchIn(viewModelScope)

        @OptIn(ExperimentalCoroutinesApi::class)
        combine(queries, retries) { query, _ -> query }
            .mapLatest { query -> searchNetwork(query) }
            .launchIn(viewModelScope)

        combine(contactsRead, networkFound) { contacts, network -> contacts to network }
            .onEach { (contacts, network) ->
                val read = contacts as? ContactsRead.Read
                // The usernames found, without this wallet's own (its identity may have been
                // restored since the search) and without the contacts already listed.
                val found = (network as? NetworkResults.Loaded)?.rows.orEmpty()
                    .filter { read != null && it.userId != read.ownIdentityId && it.userId !in read.ids }
                val held = found.mapNotNull { heldContactRow(it, read?.requests.orEmpty()) }
                val heldIds = held.mapTo(HashSet()) { it.userId }
                _uiState.update { state ->
                    state.copy(
                        // A failed read keeps the contacts last shown.
                        contacts = read?.let { (it.rows + held).sortedBy { row -> row.username.lowercase() } }
                            ?: state.contacts,
                        network = when {
                            // Contacts that cannot be read cannot be told apart from others: an error.
                            contacts == ContactsRead.Failed -> NetworkResults.Error
                            // Not partitioned yet: never list a contact among the others.
                            network is NetworkResults.Loaded && read == null -> NetworkResults.Loading
                            network is NetworkResults.Loaded ->
                                NetworkResults.Loaded(found.filter { it.userId !in heldIds })
                            else -> network
                        }
                    )
                }
            }
            .launchIn(viewModelScope)
    }

    fun onQueryChanged(query: String) {
        _uiState.update { it.copy(query = query) }
        queries.value = query
    }

    /** Search again after a failure. */
    fun retry() {
        if (_uiState.value.network == NetworkResults.Error) retries.value++
    }

    /**
     * The contacts matching [query] (all of them while it is empty), without this wallet's own
     * identity, and the contact requests held (without an identity there are no contacts).
     */
    private suspend fun readContacts(query: String): ContactsRead = try {
        val ownId = repository.ownIdentityId()
        ContactsRead.Read(
            ownId,
            repository.contacts(query.trim())
                .filter { it.dashPayProfile.userId != ownId }
                .map(::UsernameRow),
            if (ownId == null) emptyList() else repository.contactRequests()
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("send to username: contacts unreadable: {}", e.javaClass.simpleName)
        ContactsRead.Failed
    } catch (e: LinkageError) {
        log.warn("send to username: SDK native library unavailable for contacts")
        ContactsRead.Failed
    }

    /**
     * The rules of the username search ([de.schildbach.wallet.ui.SearchUserFragment]): Platform
     * only from [MIN_NETWORK_QUERY_LENGTH] characters, 500 ms after the last keystroke, a newer
     * query cancelling the older (mapLatest). Shorter queries show the contacts only, with no
     * search and no error. The rows keep everyone but this wallet's own identity; the contacts
     * among them are dropped when the state is built, against the contacts read then.
     */
    private suspend fun searchNetwork(query: String) {
        val text = query.trim()
        if (text.length < MIN_NETWORK_QUERY_LENGTH) {
            networkFound.value = NetworkResults.Idle
            return
        }
        networkFound.value = NetworkResults.Loading
        networkFound.value = try {
            val ownId = repository.ownIdentityId()
            delay(DEBOUNCE_MS) // cancelled by the next keystroke (mapLatest)
            val found = repository.searchUsernames(text)
            // Contacts already show their names: enrich only the others (best effort).
            val contactIds = (contactsRead.value as? ContactsRead.Read)?.ids.orEmpty()
            val candidates = found.map { it.identityId }.filter { it != ownId && it !in contactIds }.distinct()
            // Display names are optional: an unreadable enrichment leaves name-only rows.
            NetworkResults.Loaded(networkRows(found, ownId, emptySet(), repository.profiles(candidates)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("send to username: search failed: {}", e.javaClass.simpleName)
            NetworkResults.Error
        } catch (e: LinkageError) {
            // The SDK's native library could not load (an Error, not an Exception): a search error.
            log.warn("send to username: SDK native library unavailable")
            NetworkResults.Error
        }
    }
}
