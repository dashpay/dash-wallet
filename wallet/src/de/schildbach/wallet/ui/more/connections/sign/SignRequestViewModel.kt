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

package de.schildbach.wallet.ui.more.connections.sign

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.hasInitializedIdentityScope
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.dashpay.utils.registeredLabel
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import de.schildbach.wallet.ui.more.connections.protocol.DashPaySignUri
import de.schildbach.wallet.ui.more.connections.protocol.ReturnLink
import de.schildbach.wallet.ui.more.connections.protocol.SignFreshness
import de.schildbach.wallet.ui.more.connections.protocol.SignOrigin
import de.schildbach.wallet.ui.more.connections.protocol.SignRequest
import de.schildbach.wallet.ui.more.connections.protocol.SignStatus
import de.schildbach.wallet.ui.more.connections.protocol.SignUriException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.bitcoinj.core.NetworkParameters
import org.dashj.platform.sdk.platform.DomainDocument
import org.dashj.platform.sdk.platform.Names
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** How a request ended, and the `ac` status its return link carries. */
sealed class SignEnd(val status: SignStatus) {
    object Confirmed : SignEnd(SignStatus.OK)
    object AlreadyDone : SignEnd(SignStatus.OK)

    /** It may still go through; checking again sends the same bytes. */
    object Pending : SignEnd(SignStatus.PENDING)

    /** Signed, but no node took it, so sending it is safe. */
    object NotSent : SignEnd(SignStatus.FAILED)

    /** The nonce or revision is out of date: the app has to build a new request. */
    object Stale : SignEnd(SignStatus.STALE)
    object NotEnoughCredits : SignEnd(SignStatus.FAILED)
    data class Rejected(val reason: String) : SignEnd(SignStatus.FAILED)

    object Expired : SignEnd(SignStatus.STALE)

    /** The expiry is too far ahead, which usually means one of the two clocks is wrong. */
    object TooFarAhead : SignEnd(SignStatus.STALE)
    data class WrongNetwork(val requested: DashConnectNetwork, val wallet: DashConnectNetwork) :
        SignEnd(SignStatus.FAILED)
    object Invalid : SignEnd(SignStatus.INVALID)
    object Unsupported : SignEnd(SignStatus.UNSUPPORTED)

    /** Another identity is active, whether or not the wallet holds the requested one. The names are registered ones. */
    data class WrongIdentity(
        val requestedId: String,
        val activeId: String?,
        val requestedName: String? = null,
        val activeName: String? = null
    ) : SignEnd(SignStatus.FAILED)

    /** The wallet does not hold the identity, and has no active one to name instead. */
    data class NotHeld(val requestedId: String) : SignEnd(SignStatus.FAILED)
    object NoEligibleKey : SignEnd(SignStatus.FAILED)
    object SigningFailed : SignEnd(SignStatus.FAILED)

    /** Something the request needs could not be read or stored, so nothing was sent. */
    object Unavailable : SignEnd(SignStatus.FAILED)

    /** The wallet's own records could not be read, so the request may have been sent before. */
    object RecordsUnavailable : SignEnd(SignStatus.PENDING)
}

data class SignReviewState(
    val summary: SignSummary,
    val identityId: String,
    val username: String?,
    val key: ReviewedKey,
    /** Base58 app id claimed by the request. */
    val claimedAppId: String?,
    /** Unix seconds. */
    val expiresAt: Long,
    val minutesLeft: Int,
    /** The signing key changed since the previous review, so the user is asked again. */
    val keyChanged: Boolean = false,
    /** All of it has been on the screen, without which it cannot be approved. */
    val isSeen: Boolean = false
)

enum class SignStep { REVIEW, SIGNING, SENDING }

data class SignRequestUIState(
    /** What the user approves; kept while signing and sending. */
    val review: SignReviewState? = null,
    val step: SignStep = SignStep.REVIEW,
    /** Set once the request is over or refused. */
    val end: SignEnd? = null,
    /** A stored request is being sent or looked up again. */
    val isResuming: Boolean = false,
    /** Host of the return link; null for a scanned request or one without a link. */
    val returnHost: String? = null,
    /** After a declined request: ask whether to open this address, then close. */
    val declinedReturnUrl: String? = null,
    val isClosed: Boolean = false
) {
    val isWorking: Boolean get() = isResuming || (end == null && step != SignStep.REVIEW)

    /** Waiting for the network can take a minute, and the submission goes on without the screen. */
    val canClose: Boolean get() = !isWorking || isResuming || step == SignStep.SENDING
}

@HiltViewModel
class SignRequestViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val signer: AppTransitionSigner,
    private val processor: SignRequestProcessor,
    private val identityRepository: IdentityRepository,
    private val usernames: SdkUsernameQueries
) : ViewModel() {

    companion object {
        /** Match the arguments of `signRequestFragment` in nav_home.xml. */
        const val ARG_URI = "signUri"
        const val ARG_OPENED_FROM_URL = "openedFromUrl"
        private val log = LoggerFactory.getLogger(SignRequestViewModel::class.java)
    }

    private val uri: String = savedState.get<String>(ARG_URI).orEmpty()
    private val openedFromUrl = savedState.get<Boolean>(ARG_OPENED_FROM_URL) == true

    private val _uiState = MutableStateFlow(SignRequestUIState())
    val uiState: StateFlow<SignRequestUIState> = _uiState.asStateFlow()

    internal var clock: () -> Long = System::currentTimeMillis
    internal var walletNetwork: () -> DashConnectNetwork = ::currentNetwork

    private var request: SignRequest? = null
    private var review: TransitionReview? = null
    private var returnLink: ReturnLink? = null

    /** The identity that signs or signed the request. */
    private var signerId: String? = null
    private var job: Job? = null
    private var expiryJob: Job? = null

    /** Checks the request, once. Called when the wallet is unlocked, so nothing is read before that. */
    fun start() {
        if (job == null) check()
    }

    private fun check(keyChanged: Boolean = false) {
        job = viewModelScope.launch {
            try {
                checkRequest(keyChanged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishWith(e)
            }
        }
    }

    /** The order is the DIP's: the link, its network, its expiry, and only then a network read. */
    private suspend fun checkRequest(keyChanged: Boolean = false, afterCredits: Boolean = false) {
        val request = request ?: parse().also { request = it }
        requireNetwork(request)
        // Before the expiry, which never blocks bytes that are already signed.
        processor.find(request.network, request.transition)?.let { record ->
            signerId = record.identityId
            when (record.state) {
                // The user approved it, but nothing went out: sending it is a new tap.
                SignRecordState.SIGNED ->
                    finish(if (processor.mayHaveBeenSent(record)) SignEnd.Pending else SignEnd.NotSent)
                SignRecordState.SENT -> resume(record)
                SignRecordState.CONFIRMED -> finish(SignEnd.AlreadyDone)
            }
            return
        }
        val refusal = processor.refusal(request.network, request.transition)
        if (refusal != null && !(afterCredits && refusal.canTryAgain)) {
            signerId = refusal.identityId
            finish(endFor(refusal.result))
            return
        }
        requireFresh(request)
        val reviewed = try {
            signer.review(request.transition)
        } catch (e: AppTransitionException.NoEligibleKey) {
            // An identity that is not the active one is named first, whatever keys it has.
            e.identityId?.let { requireActive(it) }
            throw e
        } catch (e: AppTransitionException.NotHeld) {
            if (activeIdentityId() != null) requireActive(e.identityId)
            throw e
        }
        requireActive(reviewed.identityId)
        signerId = reviewed.identityId
        val summary = describe(reviewed.transition, reviewed.disabledKeys)
        val username = usernameOrNull(reviewed.identityId)
        review = reviewed
        _uiState.update {
            it.copy(
                review = SignReviewState(
                    summary = summary,
                    identityId = reviewed.identityId,
                    username = username,
                    key = reviewed.key,
                    claimedAppId = request.appId,
                    expiresAt = request.expiresAt,
                    minutesLeft = minutesLeft(request),
                    keyChanged = keyChanged
                ),
                step = SignStep.REVIEW,
                end = null
            )
        }
        watchExpiry(request)
    }

    private fun parse(): SignRequest = try {
        DashPaySignUri.parse(uri, if (openedFromUrl) SignOrigin.LINK else SignOrigin.SCANNER)
            .also { offerReturnTo(it.returnLink) }
    } catch (e: SignUriException) {
        offerReturnTo(e.returnLink)
        throw e
    }

    /** Only a request that arrived as a link on this device may go back; a scanned one never does. */
    private fun offerReturnTo(link: ReturnLink?) {
        if (!openedFromUrl || link == null) return
        returnLink = link
        _uiState.update { it.copy(returnHost = link.host) }
    }

    /** The end of the request on the sheet has come into view. */
    fun onRequestSeen() = _uiState.update { it.copy(review = it.review?.copy(isSeen = true)) }

    /**
     * Signs and submits what is on the sheet. Called after the user authenticated; [isUnlocked] is
     * checked again right before the signature, together with the network, the identity and the expiry.
     */
    fun approve(isUnlocked: () -> Boolean) {
        val request = request ?: return
        val reviewed = review ?: return
        val state = _uiState.value
        // The sheet can be declined while the PIN or biometric prompt is still opening.
        if (state.isClosed || state.declinedReturnUrl != null) return
        if (state.end != null || state.review?.isSeen != true || state.step != SignStep.REVIEW || !isUnlocked()) return
        expiryJob?.cancel()
        _uiState.update { it.copy(step = SignStep.SIGNING) }
        job = viewModelScope.launch {
            try {
                val result = processor.approve(
                    network = request.network,
                    transition = request.transition,
                    review = reviewed,
                    checkBeforeSigning = {
                        requireNetwork(request)
                        requireActive(reviewed.identityId)
                        requireFresh(request)
                        // Last: the wallet can lock while the identity is awaited.
                        if (!isUnlocked()) throw WalletLockedException()
                    },
                    checkBeforeStoring = {
                        requireNetwork(request)
                        requireActive(reviewed.identityId)
                        requireFresh(request)
                    },
                    onSigned = { _uiState.update { it.copy(step = SignStep.SENDING) } }
                )
                finish(endFor(result))
            } catch (e: CancellationException) {
                throw e
            } catch (e: WalletLockedException) {
                // Nothing was signed: the sheet is there again after the unlock.
                _uiState.update { it.copy(step = SignStep.REVIEW) }
                watchExpiry(request)
            } catch (e: AppTransitionException.KeyChanged) {
                // Off the sheet until it is reviewed again, so the user reads it from the top.
                review = null
                _uiState.update { it.copy(review = null, step = SignStep.REVIEW) }
                check(keyChanged = true)
            } catch (e: Exception) {
                finishWith(e)
            }
        }
    }

    /** "Check again" and "Try again": resumes a stored request, or starts over when no copy can be out. */
    fun retry() {
        // The job, not only the state: a second tap can come before the first one shows.
        if (job?.isActive == true || _uiState.value.isWorking) return
        val end = _uiState.value.end ?: return
        val request = request ?: return
        job = viewModelScope.launch {
            try {
                val record = processor.find(request.network, request.transition)
                if (record != null) {
                    resume(record)
                } else if (end == SignEnd.Pending || end == SignEnd.RecordsUnavailable) {
                    // The record is gone, as after a wallet reset. That settles nothing while a copy may be out.
                    processor.refusal(request.network, request.transition)?.let {
                        signerId = it.identityId
                        finish(endFor(it.result))
                    }
                } else {
                    review = null
                    _uiState.update { it.copy(review = null, step = SignStep.REVIEW, end = null) }
                    checkRequest(afterCredits = end == SignEnd.NotEnoughCredits)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishWith(e)
            }
        }
    }

    /**
     * Whether buying credits now helps this request. They go to the active identity, so another one is
     * asked for first when it is not the signer.
     */
    suspend fun canBuyCredits(): Boolean = try {
        signerId?.let { requireActive(it) }
        signerId != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        finishWith(e)
        false
    }

    private suspend fun resume(record: SignRecord) {
        _uiState.update { it.copy(isResuming = true) }
        try {
            finish(endFor(processor.resume(record)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the store throws here, and it can no longer say whether a copy is out.
            finish(SignEnd.RecordsUnavailable)
        } finally {
            _uiState.update { it.copy(isResuming = false) }
        }
    }

    /**
     * Dismissing the sheet before approving is a refusal; afterwards it only closes the screen, and
     * opening the link again shows what became of the request.
     */
    fun dismiss() {
        val state = _uiState.value
        if (!state.canClose || state.isClosed) return
        job?.cancel()
        expiryJob?.cancel()
        val declinedUrl = returnLink
            ?.takeIf { state.end == null && state.review != null && state.step == SignStep.REVIEW }
            ?.withStatus(SignStatus.DECLINED)
        _uiState.update { it.copy(declinedReturnUrl = declinedUrl, isClosed = declinedUrl == null) }
    }

    fun onReturnPromptClosed() {
        _uiState.update { it.copy(declinedReturnUrl = null, isClosed = true) }
    }

    /** The address "Return to <host>" opens, or null when there is none to offer. */
    fun returnUrl(): String? = _uiState.value.end?.let { end -> returnLink?.withStatus(end.status) }

    private fun finish(end: SignEnd) {
        expiryJob?.cancel()
        log.info("dashpay sign: {}", end.javaClass.simpleName)
        _uiState.update { it.copy(end = end) }
    }

    private fun requireNetwork(request: SignRequest) {
        val network = walletNetwork()
        if (request.network != network) throw RefusedException(SignEnd.WrongNetwork(request.network, network))
    }

    private fun requireFresh(request: SignRequest) {
        staleEnd(request)?.let { throw RefusedException(it) }
    }

    /** Why the expiry refuses [request] now, or null while it is fresh. */
    private fun staleEnd(request: SignRequest): SignEnd? = when (request.freshness(clock())) {
        SignFreshness.FRESH -> null
        SignFreshness.EXPIRED -> SignEnd.Expired
        SignFreshness.TOO_FAR_AHEAD -> SignEnd.TooFarAhead
    }

    private suspend fun requireActive(identityId: String) {
        val active = activeIdentityId()
        if (active != identityId) throw RefusedException(SignEnd.WrongIdentity(identityId, active))
    }

    private suspend fun activeIdentityId(): String? {
        identityRepository.initializationResult.filterNotNull().first().getOrThrow()
        return if (identityRepository.hasInitializedIdentityScope()) {
            identityRepository.blockchainIdentity?.uniqueIdString
        } else {
            null
        }
    }

    private suspend fun finishWith(error: Exception) {
        val end = endFor(error)
        finish(if (end is SignEnd.WrongIdentity) named(end) else end)
    }

    /** The user knows the two identities by name rather than by id. */
    private suspend fun named(end: SignEnd.WrongIdentity): SignEnd = coroutineScope {
        val requested = async { registeredNames(end.requestedId)?.firstOrNull() }
        val active = async { end.activeId?.let { usernameOrNull(it) } }
        end.copy(requestedName = requested.await(), activeName = active.await())
    }

    /**
     * The signer's name as it was registered, from Platform: the wallet may know only its normalized
     * form (dwmc0mpare), or a contested name the identity does not hold yet.
     */
    private suspend fun usernameOrNull(identityId: String): String? = try {
        val profile = identityRepository.getLocalUserProfile()?.takeIf { it.userId == identityId }
        val known = listOfNotNull(profile?.username, identityRepository.getUsername()).filter { it.isNotEmpty() }
        if (known.isEmpty()) {
            null
        } else {
            registeredNames(identityId)?.let { registeredLabel(known, it, Names::normalizeString) }
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** The names Platform has for [identityId], or null when it did not answer. */
    private suspend fun registeredNames(identityId: String): List<String>? = try {
        usernames.getDomainDocumentsByOwnerOrNull(identityId)?.map { DomainDocument(it).label }
    } catch (e: Exception) {
        // A cancellation from inside the SDK is a failed read; only our own ends the work.
        currentCoroutineContext().ensureActive()
        null
    }

    /** Keeps "valid for" current and ends the review when the request stops being fresh on the screen. */
    private fun watchExpiry(request: SignRequest) {
        expiryJob?.cancel()
        expiryJob = viewModelScope.launch {
            var end = staleEnd(request)
            while (end == null) {
                _uiState.update { it.copy(review = it.review?.copy(minutesLeft = minutesLeft(request))) }
                val left = request.expiresAt * 1000 - clock()
                delay((left % 60_000).let { if (it == 0L) 60_000L else it }.coerceAtLeast(1L))
                end = staleEnd(request)
            }
            finish(end)
        }
    }

    private fun minutesLeft(request: SignRequest): Int =
        ((request.expiresAt * 1000 - clock() + 59_999) / 60_000).toInt().coerceAtLeast(0)
}

/** The checks right before the signature found the wallet locked; the approval has to be given again. */
private class WalletLockedException : Exception("Wallet locked")

private class RefusedException(val end: SignEnd) : Exception(end.javaClass.simpleName)

internal fun endFor(result: SubmitResult): SignEnd = when (result) {
    is SubmitResult.Confirmed -> if (result.alreadyDone) SignEnd.AlreadyDone else SignEnd.Confirmed
    is SubmitResult.Pending -> SignEnd.Pending
    SubmitResult.NotSent -> SignEnd.NotSent
    SubmitResult.Stale -> SignEnd.Stale
    SubmitResult.InsufficientCredits -> SignEnd.NotEnoughCredits
    is SubmitResult.Rejected -> SignEnd.Rejected(safeText(result.message))
}

internal fun endFor(error: Exception): SignEnd = when (error) {
    is RefusedException -> error.end
    is RecordsUnreadableException -> SignEnd.RecordsUnavailable
    is SignUriException -> if (error.status == SignStatus.UNSUPPORTED) SignEnd.Unsupported else SignEnd.Invalid
    is AppTransitionException.Unsupported, is IncompleteDescriptionException -> SignEnd.Unsupported
    is AppTransitionException.Invalid -> SignEnd.Invalid
    is AppTransitionException.NotHeld -> SignEnd.NotHeld(error.identityId)
    is AppTransitionException.NoEligibleKey -> SignEnd.NoEligibleKey
    is AppTransitionException.SigningFailed -> SignEnd.SigningFailed
    else -> SignEnd.Unavailable
}

/** The network selector a request for this wallet must carry. */
private fun currentNetwork() = when (Constants.NETWORK_PARAMETERS.id) {
    NetworkParameters.ID_MAINNET -> DashConnectNetwork.MAINNET
    NetworkParameters.ID_TESTNET -> DashConnectNetwork.TESTNET
    else -> DashConnectNetwork.DEVNET
}
