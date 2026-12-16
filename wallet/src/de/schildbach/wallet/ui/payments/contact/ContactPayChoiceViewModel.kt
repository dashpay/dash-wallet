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

package de.schildbach.wallet.ui.payments.contact

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.database.entity.DashPayProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * The pay choice of one contact (MO-1244).
 *
 * @property contactUserId the contact's identity id (base58); empty until [open].
 * @property username the contact's username, as the review resolves it.
 * @property displayName the contact's display name, replaced by the Platform read when it lands.
 * @property avatarUrl the contact's avatar, replaced by the Platform read when it lands.
 */
data class ContactPayChoiceUIState(
    val contactUserId: String = "",
    val username: String = "",
    val displayName: String = "",
    val avatarUrl: String = "",
    val core: CoreAvailability = CoreAvailability.Checking,
    val shielded: ShieldedAvailability = ShieldedAvailability.Checking
)

/**
 * The Core / Shielded choice for a contact (MO-1244), before any amount is entered.
 *
 * One read per opening ([open]; a recreated view of the same sheet reads nothing) and one per
 * Check again ([recheck], offered only after a read that could not be checked):
 * - Core: offered only while the held contact is established.
 * - Shielded: the contact's profile is read from Platform (fresh name, avatar and shielded
 *   address; the newer profile is stored, so the contact list shows it too), then, when an
 *   address is published, the SDK's tip review decides. Both run within [READ_DEADLINE_MS].
 *   A failed or late read is "could not be checked", never "has not published".
 *
 * Each read carries a generation: a read replaced by a newer one publishes nothing.
 */
@HiltViewModel
class ContactPayChoiceViewModel @Inject constructor(
    private val repository: ContactPayChoiceRepository
) : ViewModel() {

    companion object {
        /** As iOS's `ContactRecipientReader.deadline`: the read answers within 30 s, or could not be checked. */
        @VisibleForTesting
        internal const val READ_DEADLINE_MS = 30_000L

        private val log = LoggerFactory.getLogger(ContactPayChoiceViewModel::class.java)
    }

    private val _uiState = MutableStateFlow(ContactPayChoiceUIState())
    val uiState: StateFlow<ContactPayChoiceUIState> = _uiState.asStateFlow()

    private var opened = false
    private var generation = 0L
    private var shieldedJob: Job? = null
    private var coreJob: Job? = null

    /** Start this opening's read for [profile]'s contact; later calls (a recreated view) do nothing. */
    fun open(profile: DashPayProfile) {
        if (opened) return
        opened = true
        _uiState.value = ContactPayChoiceUIState(
            contactUserId = profile.userId,
            username = profile.username,
            displayName = profile.displayName,
            avatarUrl = profile.avatarUrl
        )
        readCore()
        readShielded()
    }

    /** One more read, only after a read that could not be checked. */
    fun recheck() {
        val state = _uiState.value
        if (!opened || state.shielded != ShieldedAvailability.CouldNotCheck) return
        if (state.core == CoreAvailability.CouldNotCheck) readCore()
        readShielded()
    }

    private fun readCore() {
        val userId = _uiState.value.contactUserId
        coreJob?.cancel()
        _uiState.update { it.copy(core = CoreAvailability.Checking) }
        coreJob = viewModelScope.launch {
            val core = try {
                coreAvailabilityOf(repository.localContact(userId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("pay choice: contact read failed: {}", e.javaClass.simpleName)
                CoreAvailability.CouldNotCheck
            }
            _uiState.update { it.copy(core = core) }
        }
    }

    private fun readShielded() {
        val state = _uiState.value
        val readGeneration = ++generation
        shieldedJob?.cancel()
        _uiState.update { it.copy(shielded = ShieldedAvailability.Checking) }
        shieldedJob = viewModelScope.launch {
            val shielded = try {
                withTimeout(READ_DEADLINE_MS) {
                    checkShielded(state.contactUserId, state.username, readGeneration)
                }
            } catch (e: TimeoutCancellationException) {
                log.info("pay choice: shielded read reached the deadline")
                ShieldedAvailability.CouldNotCheck
            }
            if (readGeneration == generation) {
                _uiState.update { it.copy(shielded = shielded) }
            }
        }
    }

    private suspend fun checkShielded(userId: String, username: String, readGeneration: Long): ShieldedAvailability {
        if (username.isBlank()) {
            return ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_UNKNOWN)
        }
        val profile = try {
            repository.currentProfile(userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("pay choice: profile read failed: {}", e.javaClass.simpleName)
            return ShieldedAvailability.CouldNotCheck
        }
        if (profile != null) {
            showFreshProfile(DashPayProfile.fromDocument(profile.document, username), readGeneration)
        }
        shieldedPrecheck(profile)?.let { return it }
        val review = try {
            repository.reviewShieldedTip(username, userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("pay choice: tip review refused: {}", e.javaClass.simpleName)
            return shieldedAvailabilityOf(e)
        }
        return shieldedAvailabilityOf(review, userId)
    }

    /**
     * The profile as Platform has it now replaces the shown name and avatar (a cleared field
     * shows cleared), and is stored when newer than the held one. A failed store keeps what is
     * shown; the read itself already answered.
     */
    private suspend fun showFreshProfile(fresh: DashPayProfile, readGeneration: Long) {
        if (readGeneration == generation) {
            _uiState.update { it.copy(displayName = fresh.displayName, avatarUrl = fresh.avatarUrl) }
        }
        try {
            repository.saveProfileIfNewer(fresh)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("pay choice: storing the fresh profile failed: {}", e.javaClass.simpleName)
        }
    }
}
