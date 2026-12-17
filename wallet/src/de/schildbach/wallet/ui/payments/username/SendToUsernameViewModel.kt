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
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.data.UsernameSortOrderBy
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.ResolvedUsername
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SDK_PLATFORM_QUERY_TIMEOUT_MS
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** One username on the Send to username screen, opened in the profile sheet when tapped. */
data class UsernameRow(val result: UsernameSearchResult) {
    val userId: String get() = result.dashPayProfile.userId
    val username: String get() = result.username
    val displayName: String get() = result.dashPayProfile.displayName
    val avatarUrl: String get() = result.dashPayProfile.avatarUrl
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
 * @property contacts the contacts matching [query] (all of them while it is empty).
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
    private val sdkProfileQueries: SdkProfileQueries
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
     * The contacts matching [query] (anyone whose request the wallet holds): none without an
     * identity. Throws when the local read fails.
     */
    suspend fun contacts(query: String): List<UsernameSearchResult> {
        val resource = identityRepository.searchContacts(query, UsernameSortOrderBy.USERNAME)
        if (resource.status != Status.SUCCESS) throw IllegalStateException("contacts could not be read")
        return resource.data.orEmpty()
    }

    /**
     * Usernames starting with [query] on Platform ([SdkUsernameQueries.searchUsernames]); throws
     * on failure. Unbounded: it returns when the native call does, so the caller can bound its
     * wait and still know when the call is over ([SendToUsernameViewModel]'s single flight).
     */
    suspend fun searchUsernames(query: String): List<ResolvedUsername> =
        withContext(Dispatchers.IO) { sdkUsernameQueries.searchUsernames(query, NETWORK_LIMIT, bounded = false) }

    /**
     * The profiles of [identityIds], for the rows' display names and avatars; empty when they
     * cannot be read (the rows then show the username only). Unbounded, as [searchUsernames].
     */
    suspend fun profiles(identityIds: List<String>): Map<String, DashPayProfile> {
        if (identityIds.isEmpty()) return emptyMap()
        return try {
            val documents = withContext(Dispatchers.IO) {
                sdkProfileQueries.getProfileDocumentsOrNull(identityIds.map { Identifier.from(it) }, bounded = false)
            } ?: return emptyMap()
            documents.associate { it.ownerId.toString() to DashPayProfile.fromDocument(it, "") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("send to username: profiles unreadable: {}", e.javaClass.simpleName)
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
 * Send → Send to username (MO-1245): contacts that match what the user types, then the other
 * usernames on Platform that match (through the SDK alone), with or without an identity —
 * without one there are no contacts. A row opens the profile sheet. A failed search shows an
 * error with a retry, never an empty result.
 */
@HiltViewModel
class SendToUsernameViewModel internal constructor(
    private val repository: SendToUsernameRepository,
    private val attemptDispatcher: CoroutineDispatcher
) : ViewModel() {

    @Inject
    constructor(repository: SendToUsernameRepository) : this(repository, Dispatchers.IO)

    companion object {
        @VisibleForTesting
        internal const val DEBOUNCE_MS = 300L

        /** How long one search waits for Platform, as any other bounded SDK Platform read. */
        @VisibleForTesting
        internal const val SEARCH_WAIT_MS = SDK_PLATFORM_QUERY_TIMEOUT_MS

        private val log = LoggerFactory.getLogger(SendToUsernameViewModel::class.java)
    }

    private val _uiState = MutableStateFlow(SendToUsernameUIState())
    val uiState: StateFlow<SendToUsernameUIState> = _uiState.asStateFlow()

    private val queries = MutableStateFlow("")
    private val retries = MutableStateFlow(0)

    /**
     * The one network search running now (the username search and its profile enrichment), for
     * the native calls' whole lifetime. A new query never starts another while it runs: it waits
     * for it to end, then runs. The attempt is not a child of the waiting query, so a query
     * replaced by a newer one (mapLatest) stops waiting without ending the call, and its result
     * is dropped. Read and written on the main thread only.
     */
    private var networkAttempt: Deferred<NetworkFound>? = null

    private class NetworkFound(val names: List<ResolvedUsername>, val profiles: Map<String, DashPayProfile>)

    init {
        @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
        combine(queries, retries) { query, _ -> query }
            .mapLatest { query -> search(query) }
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

    private suspend fun search(query: String) {
        val text = query.trim()
        if (text.isNotEmpty()) {
            _uiState.update { it.copy(network = NetworkResults.Loading) }
            delay(DEBOUNCE_MS) // cancelled by the next key press (mapLatest)
        }
        try {
            val ownId = repository.ownIdentityId()
            val contacts = repository.contacts(text)
                .filter { it.dashPayProfile.userId != ownId }
                .map(::UsernameRow)
            _uiState.update { it.copy(contacts = contacts) }
            if (text.isEmpty()) {
                _uiState.update { it.copy(network = NetworkResults.Idle) }
                return
            }
            val contactIds = contacts.map { it.userId }.toSet()
            val found = searchNetwork(text, ownId, contactIds)
            val rows = networkRows(found.names, ownId, contactIds, found.profiles)
            _uiState.update { it.copy(network = NetworkResults.Loaded(rows)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("send to username: search failed: {}", e.javaClass.simpleName)
            _uiState.update { it.copy(network = NetworkResults.Error) }
        }
    }

    /**
     * Single flight: waits (bounded) for a running attempt to end, then starts this query's own
     * and waits (bounded) for it. Throws when a wait reaches [SEARCH_WAIT_MS]; the attempt keeps
     * running and the next query waits for it.
     */
    private suspend fun searchNetwork(text: String, ownId: String?, contactIds: Set<String>): NetworkFound {
        networkAttempt?.let { running ->
            withTimeoutOrNull(SEARCH_WAIT_MS) { running.join() }
                ?: throw IllegalStateException("an earlier username search is still running")
        }
        val attempt = viewModelScope.async(attemptDispatcher) {
            val names = repository.searchUsernames(text)
            val candidates = names.map { it.identityId }.filter { it != ownId && it !in contactIds }.distinct()
            NetworkFound(names, repository.profiles(candidates))
        }
        networkAttempt = attempt
        return withTimeoutOrNull(SEARCH_WAIT_MS) { attempt.await() }
            ?: throw IllegalStateException("username search timed out")
    }
}
