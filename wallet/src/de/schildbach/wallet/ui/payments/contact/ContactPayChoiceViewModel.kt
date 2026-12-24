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
import de.schildbach.wallet.ui.payments.username.UsernamePayExecution
import de.schildbach.wallet.ui.payments.username.UsernamePayExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * The pay choice of one recipient (MO-1244 contacts, MO-1245 any username).
 *
 * @property contactUserId the contact's identity id (base58); empty until [open].
 * @property username the contact's username, as the review resolves it.
 */
data class ContactPayChoiceUIState(
    val contactUserId: String = "",
    val username: String = "",
    val core: CoreAvailability = CoreAvailability.Checking,
    val shielded: ShieldedAvailability = ShieldedAvailability.Checking
)

/**
 * The Core / Shielded choice for a recipient (MO-1244, MO-1245), before any amount is entered.
 *
 * One read per opening ([open]; a recreated view of the same sheet reads nothing) and one per
 * Check again ([recheck], offered on each part that could not be checked, re-reading only those):
 * - Core: offered while the wallet holds the recipient's request ([coreAvailabilityOf]); hidden
 *   for anyone else (a non-contact, or every recipient of a payer without an identity).
 * - Shielded: the username is resolved on Platform (not found has its own reason), the
 *   recipient's profile is read for its published shielded address (nothing is stored or shown),
 *   then the SDK's tip review decides — with the contact id for a contact, none for anyone else,
 *   whose review must name the identity the username resolved to. Within [READ_DEADLINE_MS].
 *   A failed or late read is "could not be checked", never "has not published".
 *   While the app is sending a private payment to this same recipient ([UsernamePayExecutor]),
 *   an earlier payment is pending whatever the review says. A review is shown only if that
 *   payment has not changed since the review began: otherwise, and when it changes later, the
 *   review is read again.
 *
 * Each read (Core and Shielded apart) carries a generation: a read replaced by a newer one
 * publishes nothing.
 */
@HiltViewModel
class ContactPayChoiceViewModel @Inject constructor(
    private val repository: ContactPayChoiceRepository,
    private val usernamePayExecutor: UsernamePayExecutor
) : ViewModel() {

    companion object {
        /** As iOS's `ContactRecipientReader.deadline`: the read answers within 30 s, or could not be checked. */
        @VisibleForTesting
        internal const val READ_DEADLINE_MS = 30_000L

        private val PAYMENT_PENDING =
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING)

        private val log = LoggerFactory.getLogger(ContactPayChoiceViewModel::class.java)
    }

    private val _uiState = MutableStateFlow(ContactPayChoiceUIState())
    val uiState: StateFlow<ContactPayChoiceUIState> = _uiState.asStateFlow()

    private var opened = false
    private var generation = 0L
    private var coreGeneration = 0L
    private var shieldedJob: Job? = null
    private var coreJob: Job? = null

    /** Start this opening's read for [profile]'s contact; later calls (a recreated view) do nothing. */
    fun open(profile: DashPayProfile) {
        if (opened) return
        opened = true
        _uiState.value = ContactPayChoiceUIState(
            contactUserId = profile.userId,
            username = profile.username
        )
        readCore()
        val payment = paymentToRecipient()
        readShielded()
        // A payment to this recipient that starts or ends while the choice is open replaces the
        // answer: one read before (or during) the payment says nothing about it. Compared as the
        // payment, not as "is one running": one that started and ended unseen still differs.
        viewModelScope.launch {
            usernamePayExecutor.state
                .map { usernamePaymentTo(profile.userId, it) }
                .distinctUntilChanged()
                .dropWhile { it == payment }
                .collect { readShielded() }
        }
    }

    /** The app's own private payment to this recipient now, if any. */
    private fun paymentToRecipient(): UsernamePayExecution? =
        usernamePaymentTo(_uiState.value.contactUserId, usernamePayExecutor.state.value)

    /**
     * Check again: re-reads only the part(s) that could not be checked (Core, Shielded or both);
     * a part that answered keeps its answer. Nothing while either part is still being read.
     */
    fun recheck() {
        val state = _uiState.value
        if (!opened) return
        if (state.core == CoreAvailability.Checking || state.shielded == ShieldedAvailability.Checking) return
        if (state.core == CoreAvailability.CouldNotCheck) readCore()
        if (state.shielded == ShieldedAvailability.CouldNotCheck) readShielded()
    }

    private fun readCore() {
        val userId = _uiState.value.contactUserId
        val username = _uiState.value.username
        val readGeneration = ++coreGeneration
        coreJob?.cancel()
        _uiState.update { it.copy(core = CoreAvailability.Checking) }
        coreJob = viewModelScope.launch {
            val core = try {
                coreAvailabilityOf(repository.localContact(userId, username))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("pay choice: contact read failed: {}", e.javaClass.simpleName)
                CoreAvailability.CouldNotCheck
            }
            if (readGeneration == coreGeneration) {
                _uiState.update { it.copy(core = core) }
            }
        }
    }

    private fun readShielded() {
        val state = _uiState.value
        val readGeneration = ++generation
        shieldedJob?.cancel()
        val payment = paymentToRecipient()
        if (payment is UsernamePayExecution.Sending) {
            _uiState.update { it.copy(shielded = PAYMENT_PENDING) }
            return
        }
        _uiState.update { it.copy(shielded = ShieldedAvailability.Checking) }
        shieldedJob = viewModelScope.launch {
            val shielded = try {
                withTimeout(READ_DEADLINE_MS) {
                    checkShielded(state.contactUserId, state.username)
                }
            } catch (e: TimeoutCancellationException) {
                log.info("pay choice: shielded read reached the deadline")
                ShieldedAvailability.CouldNotCheck
            }
            if (readGeneration == generation) {
                if (paymentToRecipient() == payment) {
                    _uiState.update { it.copy(shielded = shielded) }
                } else {
                    // A payment started or ended since the read began, and is not collected yet.
                    readShielded()
                }
            }
        }
    }

    private suspend fun checkShielded(userId: String, username: String): ShieldedAvailability {
        if (username.isBlank()) {
            return ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_UNKNOWN)
        }
        return try {
            // A contact (we hold their request) is reviewed with its id; anyone else with none.
            val contactId = reviewContactIdOf(userId, repository.localContact(userId, username))
            val resolved = repository.resolveUsername(username)
            if (contactId == null) {
                nonContactNameCheck(resolved, userId)?.let { return it }
            } else if (resolved == null) {
                return ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_NOT_FOUND)
            }
            val profile = repository.currentProfile(userId)
            shieldedPrecheck(profile)?.let { return it }
            val review = try {
                repository.reviewShieldedTip(username, contactId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("pay choice: tip review refused: {}", e.javaClass.simpleName)
                return shieldedAvailabilityOf(e)
            } catch (e: LinkageError) {
                // The SDK's native library could not load (an Error, not an Exception).
                log.warn("pay choice: SDK native library unavailable for the review")
                return ShieldedAvailability.CouldNotCheck
            }
            if (contactId == null && review != null && resolved != null &&
                !reviewMatchesRecipient(review, resolved.identityId)
            ) {
                return ShieldedAvailability.CouldNotCheck
            }
            shieldedAvailabilityOf(review, userId, profile?.displayName, contactId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("pay choice: recipient read failed: {}", e.javaClass.simpleName)
            ShieldedAvailability.CouldNotCheck
        } catch (e: LinkageError) {
            // The SDK's native library could not load (an Error, not an Exception): unknown.
            log.warn("pay choice: SDK native library unavailable")
            ShieldedAvailability.CouldNotCheck
        }
    }
}
