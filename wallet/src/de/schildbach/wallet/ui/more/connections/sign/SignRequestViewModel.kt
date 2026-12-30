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
import de.schildbach.wallet.service.platform.sdk.MissingKeys
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.ui.more.connections.ConnectRequestGate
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.bitcoinj.core.NetworkParameters
import org.dash.wallet.common.money.Dash
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.slf4j.LoggerFactory
import java.math.BigInteger
import javax.inject.Inject

/** How a request ended, and the `ac` status its return link carries: null while nothing was decided. */
sealed class SignEnd(val status: SignStatus?) {
    object Confirmed : SignEnd(SignStatus.OK)
    object AlreadyDone : SignEnd(SignStatus.OK)

    /** It may still go through; checking again sends the same bytes. */
    object Pending : SignEnd(SignStatus.PENDING)

    /** Signed, but no node took it, so sending it is safe. */
    object NotSent : SignEnd(SignStatus.FAILED)

    /** The nonce or revision is out of date: the app has to build a new request. */
    object Stale : SignEnd(SignStatus.STALE)

    /** Signed, and refused for its balance. With more credits the same bytes can be sent again. */
    data class NotEnoughCredits(
        val topUp: TopUpOffer? = null,
        val source: SendBalance? = null,
        /** What the user authenticates for to top up and send it again; null without a [source]. */
        val approval: SignApproval? = null
    ) : SignEnd(SignStatus.FAILED)

    /** The credits may still be on their way, so nothing was signed. */
    object TopUpUnknown : SignEnd(SignStatus.FAILED)
    data class Rejected(val reason: String) : SignEnd(SignStatus.FAILED)

    object Expired : SignEnd(SignStatus.STALE)

    /** The expiry is too far ahead, which usually means one of the two clocks is wrong. */
    object TooFarAhead : SignEnd(SignStatus.STALE)
    data class WrongNetwork(val requested: DashConnectNetwork, val wallet: DashConnectNetwork) :
        SignEnd(SignStatus.FAILED)
    object Invalid : SignEnd(SignStatus.INVALID)
    object Unsupported : SignEnd(SignStatus.UNSUPPORTED)

    /** This wallet holds the identity, but another one is active. The user can switch to it. */
    data class OtherIdentity(val requestedId: String, val requestedName: String? = null) : SignEnd(SignStatus.FAILED)

    /** This wallet does not hold the identity, and uses another one. The names are registered ones. */
    data class WrongIdentity(
        val requestedId: String,
        val activeId: String,
        val requestedName: String? = null,
        val activeName: String? = null
    ) : SignEnd(SignStatus.FAILED)

    /** The wallet has no identity at all. */
    data class NotHeld(val requestedId: String) : SignEnd(SignStatus.FAILED)
    object NoEligibleKey : SignEnd(SignStatus.FAILED)
    object SigningFailed : SignEnd(SignStatus.FAILED)

    /** Something the request needs could not be read or stored, so nothing was decided or sent. */
    object Unavailable : SignEnd(null)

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
    val origin: SignOrigin = SignOrigin.LINK,
    /** Host of the request's return link, which a scanned request also shows but never opens. */
    val claimedHost: String? = null,
    /** What the wallet knows about the identities the request names, by id. */
    val people: Map<String, SignPerson> = emptyMap(),
    /** Set when the identity's balance is too low. */
    val topUp: TopUpOffer? = null,
    /** The balance the user pays the top-up from. */
    val source: SendBalance? = null,
    /** All of it has been on the screen, without which it cannot be approved. */
    val isSeen: Boolean = false
) {
    val involvesMasterKey: Boolean
        get() = summary.changesMasterKey || key.securityLevel == SecurityLevel.MASTER

    val canApprove: Boolean get() = isSeen && (topUp == null || source != null)

    val approval: SignApproval get() = summary.approval(topUp)
}

/** What the user authenticates for: the amount counts as a payment's does, and a risk always needs the PIN. */
data class SignApproval(val amount: Dash, val needsPin: Boolean)

private fun TopUpOffer?.offers(source: SendBalance): Boolean = this?.sources.orEmpty().any { it.balance == source }

/** The app can raise the fee without limit, so it counts too, except the usual one of a request that spends nothing. */
private fun SignSummary.approval(topUp: TopUpOffer?): SignApproval {
    val toppedUp = topUp?.let { creditsOf(it.amount) } ?: BigInteger.ZERO
    val isFree = cost.spent.signum() == 0 && feeIncreasePercent == 0
    val own = if (isFree) BigInteger.ZERO else cost.total
    return SignApproval(Dash(ceilToDuffs(own + toppedUp)), isRisky)
}

enum class SignStep { REVIEW, TOPPING_UP, SIGNING, SENDING }

/** Said on the sheet above its buttons. */
enum class SignNote {
    /** What would sign it changed since the previous review, so the user is asked again. */
    CHANGED,
    TOP_UP_NOT_SENT
}

data class SignRequestUIState(
    /** What the user approves; kept while signing and sending. */
    val review: SignReviewState? = null,
    val step: SignStep = SignStep.REVIEW,
    /** Set once the request is over or refused. */
    val end: SignEnd? = null,
    val note: SignNote? = null,
    /** Credits were paid in for this request; they stay on the identity whatever becomes of the request. */
    val isToppedUp: Boolean = false,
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
    val canClose: Boolean get() = !isWorking || isResuming || step == SignStep.SENDING || step == SignStep.TOPPING_UP
}

@HiltViewModel
class SignRequestViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val signer: AppTransitionSigner,
    private val processor: SignRequestProcessor,
    private val wallet: SignWallet,
    private val topUps: SignTopUp,
    private val analytics: SignAnalytics,
    private val missingKeys: MissingKeys
) : ViewModel() {

    companion object {
        /** Match the arguments of `signRequestFragment` in nav_home.xml. */
        const val ARG_URI = "signUri"
        const val ARG_OPENED_FROM_URL = "openedFromUrl"
        private val log = LoggerFactory.getLogger(SignRequestViewModel::class.java)
    }

    private val uri: String = savedState.get<String>(ARG_URI).orEmpty()
    private val openedFromUrl = savedState.get<Boolean>(ARG_OPENED_FROM_URL) == true
    private val origin = if (openedFromUrl) SignOrigin.LINK else SignOrigin.SCANNER

    private val _uiState = MutableStateFlow(SignRequestUIState())
    val uiState: StateFlow<SignRequestUIState> = _uiState.asStateFlow()

    internal var clock: () -> Long = System::currentTimeMillis
    internal var walletNetwork: () -> DashConnectNetwork = ::currentNetwork

    private var request: SignRequest? = null
    private var review: TransitionReview? = null
    private var returnLink: ReturnLink? = null
    private var wasApproved = false
    private var job: Job? = null
    private var expiryJob: Job? = null

    init {
        ConnectRequestGate.open(this)
    }

    override fun onCleared() = ConnectRequestGate.close(this)

    /** Checks the request, once. Called when the wallet is unlocked, so nothing is read before that. */
    fun start() {
        if (job != null) return
        analytics.received(origin)
        check()
    }

    private fun check(note: SignNote? = null) = launchWork { checkRequest(note) }

    private fun launchWork(block: suspend () -> Unit) {
        job = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishWith(e)
            }
        }
    }

    /** The order is the DIP's: the link, its network, its expiry, and only then a network read. */
    private suspend fun checkRequest(note: SignNote? = null) {
        val request = request ?: parse().also { request = it }
        requireNetwork(request)
        val scope = wallet.scope()
        // A sheet closed meanwhile left it running.
        processor.running(scope, request.transition)?.let { running ->
            wasApproved = true
            val outcome = resuming {
                try {
                    running.await()
                } catch (e: TopUpNotSentException) {
                    null
                }
            }
            if (outcome != null) {
                finish(endFor(outcome))
                return
            }
            // Nothing was paid or signed, so the request is there to approve again.
            wasApproved = false
        }
        // Before the expiry, which never blocks bytes that are already signed.
        processor.find(scope, request.transition)?.let { record ->
            when (record.state) {
                // The user approved it, but nothing went out: sending it is a new tap.
                SignRecordState.SIGNED ->
                    finish(if (processor.mayHaveBeenSent(record)) SignEnd.Pending else SignEnd.NotSent)
                SignRecordState.LOW_BALANCE -> finish(SignEnd.NotEnoughCredits())
                SignRecordState.SENT, SignRecordState.LANDED -> resume(record)
                SignRecordState.CONFIRMED -> finish(SignEnd.AlreadyDone)
            }
            return
        }
        processor.refusal(scope, request.transition)?.let {
            finish(endFor(it.result))
            return
        }
        requireFresh(request)
        if (wallet.isAvailable() == false) throw RefusedException(SignEnd.Unsupported)
        val reviewed = try {
            signer.review(request.transition)
        } catch (e: AppTransitionException.NoEligibleKey) {
            // An identity that is not the active one is named first, whatever keys it has.
            e.identityId?.let {
                requireActive(it)
                missingKeys.request(it)
            }
            throw e
        } catch (e: AppTransitionException.NotHeld) {
            wallet.activeIdentityId()?.let { throw RefusedException(SignEnd.WrongIdentity(e.identityId, it)) }
            throw e
        }
        requireActive(reviewed.identityId)
        val state = reviewState(request, reviewed)
        review = reviewed
        analytics.shown(state.summary)
        _uiState.update { it.copy(review = state, step = SignStep.REVIEW, end = null, note = note) }
        watchExpiry(request)
    }

    private suspend fun reviewState(
        request: SignRequest,
        reviewed: TransitionReview
    ): SignReviewState = coroutineScope {
        val summary = describe(reviewed.transition, reviewed.namedKeys)
        val username = async { wallet.username(reviewed.identityId) }
        val people = async { wallet.people(summary.recipientIds) }
        // An unknown balance is left to Platform, which refuses what it cannot pay.
        val topUp = async {
            wallet.balance(reviewed.identityId)?.let { topUps.offer(reviewed.identityId, summary.cost, it) }
        }
        SignReviewState(
            summary = summary,
            identityId = reviewed.identityId,
            username = username.await(),
            key = reviewed.key,
            claimedAppId = request.appId,
            expiresAt = request.expiresAt,
            minutesLeft = minutesLeft(request),
            origin = origin,
            claimedHost = request.returnLink?.host,
            people = people.await(),
            topUp = topUp.await(),
            source = topUp.await()?.preselected
        )
    }

    private fun parse(): SignRequest = try {
        DashPaySignUri.parse(uri, origin).also { offerReturnTo(it.returnLink) }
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

    /** The balance to pay a top-up from, on the review or after Platform refused the request for its balance. */
    fun selectSource(source: SendBalance) = _uiState.update { state ->
        val end = state.end
        when {
            state.isWorking -> state
            end is SignEnd.NotEnoughCredits && end.topUp.offers(source) ->
                state.copy(end = end.copy(source = source))
            state.review?.topUp.offers(source) ->
                state.copy(review = state.review?.copy(source = source))
            else -> state
        }
    }

    /** What the user has to authenticate for now, or null when there is nothing to approve. */
    fun approval(): SignApproval? {
        val state = _uiState.value
        val end = state.end
        return when {
            state.isWorking || state.isClosed || state.declinedReturnUrl != null -> null
            end is SignEnd.NotEnoughCredits -> end.approval.takeIf { end.source != null }
            end == null -> state.review?.takeIf { it.canApprove }?.approval
            else -> null
        }
    }

    /**
     * Pays in what is missing, then signs and submits what is on the sheet. Called after the user
     * authenticated; [isUnlocked] is checked again right before the first thing that cannot be undone,
     * together with the network, the identity and the expiry. The one approval covers both.
     */
    fun approve(isUnlocked: () -> Boolean) {
        // The sheet can be declined while the PIN or biometric prompt is still opening.
        if (approval() == null || !isUnlocked()) return
        val end = _uiState.value.end
        if (end is SignEnd.NotEnoughCredits) {
            topUpAndSendAgain(end, isUnlocked)
        } else {
            signAndSend(isUnlocked)
        }
    }

    private fun signAndSend(isUnlocked: () -> Boolean) {
        val request = request ?: return
        val reviewed = review ?: return
        val shown = _uiState.value.review ?: return
        expiryJob?.cancel()
        wasApproved = true
        analytics.approved(toppedUp = shown.topUp != null)
        _uiState.update {
            it.copy(step = if (shown.topUp == null) SignStep.SIGNING else SignStep.TOPPING_UP, note = null)
        }
        var isToppedUp = false
        suspend fun requireUnchanged() {
            requireNetwork(request)
            requireActive(reviewed.identityId)
            requireFresh(request)
        }
        fun requireUnlocked() {
            if (!isUnlocked()) throw WalletLockedException()
        }
        val topUp = shown.topUp?.let { offer ->
            suspend {
                isToppedUp = pay(
                    reviewed.walletId,
                    reviewed.identityId,
                    checkNotNull(shown.source),
                    offer.amount,
                    shown.summary.cost.total
                ) {
                    requireUnchanged()
                    requireUnlocked()
                }
                _uiState.update { it.copy(step = SignStep.SIGNING) }
            }
        }
        job = viewModelScope.launch {
            try {
                val result = processor.approve(
                    scope = SignScope(wallet.scope().chain, reviewed.walletId),
                    transition = request.transition,
                    review = reviewed,
                    topUp = topUp,
                    checkBeforeSigning = {
                        requireUnchanged()
                        // Last: the wallet can lock while the identity is awaited. A top-up was already
                        // paid under this approval, which a phone that locks itself meanwhile does not undo.
                        if (!isToppedUp) requireUnlocked()
                    },
                    checkBeforeStoring = { requireUnchanged() },
                    onSigned = { _uiState.update { it.copy(step = SignStep.SENDING) } }
                )
                finish(endFor(result))
            } catch (e: CancellationException) {
                throw e
            } catch (e: WalletLockedException) {
                // Nothing was signed: the sheet is there again after the unlock.
                backToReview(request)
            } catch (e: TopUpNotSentException) {
                backToReview(request, SignNote.TOP_UP_NOT_SENT)
            } catch (e: AppTransitionException.KeyChanged) {
                reviewAgain()
            } catch (e: AppTransitionException.WalletChanged) {
                reviewAgain()
            } catch (e: Exception) {
                finishWith(e)
            }
        }
    }

    private fun backToReview(request: SignRequest, note: SignNote? = null) {
        wasApproved = false
        _uiState.update { it.copy(step = SignStep.REVIEW, note = note) }
        watchExpiry(request)
    }

    /** Off the sheet until it is reviewed again, so the user reads it from the top. */
    private fun reviewAgain() {
        wasApproved = false
        review = null
        _uiState.update { it.copy(review = null, step = SignStep.REVIEW) }
        check(SignNote.CHANGED)
    }

    /** Whether anything was paid. */
    private suspend fun pay(
        walletId: String,
        identityId: String,
        source: SendBalance,
        amount: Dash,
        needed: BigInteger,
        checkBeforePaying: suspend () -> Unit
    ): Boolean {
        when (topUps.pay(walletId, identityId, source, amount, needed, checkBeforePaying)) {
            TopUpResult.ARRIVED -> _uiState.update { it.copy(isToppedUp = true) }
            TopUpResult.NOT_NEEDED -> return false
            TopUpResult.NOT_SENT -> throw TopUpNotSentException()
            TopUpResult.UNKNOWN -> throw RefusedException(SignEnd.TopUpUnknown)
        }
        return true
    }

    /** The request is signed already: after the top-up the same bytes go out again. */
    private fun topUpAndSendAgain(end: SignEnd.NotEnoughCredits, isUnlocked: () -> Boolean) {
        val offer = end.topUp ?: return
        val source = end.source ?: return
        val request = request ?: return
        analytics.approved(toppedUp = true)
        wasApproved = true
        launchWork {
            resuming {
                val record = processor.find(wallet.scope(), request.transition)
                if (record == null) {
                    finish(end)
                    return@resuming
                }
                try {
                    val result = processor.resume(record) {
                        val needed = checkNotNull(summaryOrNull()) { "Unknown cost" }.cost.total
                        suspend fun requireUnlockedSigner() {
                            requireActive(record.identityId)
                            if (!isUnlocked()) throw WalletLockedException()
                        }
                        val walletId = record.scope.walletId
                        if (!pay(walletId, record.identityId, source, offer.amount, needed, ::requireUnlockedSigner)) {
                            requireUnlockedSigner()
                        }
                    }
                    finish(endFor(result))
                } catch (e: WalletLockedException) {
                    finish(end)
                } catch (e: TopUpNotSentException) {
                    finish(end, SignNote.TOP_UP_NOT_SENT)
                }
            }
        }
    }

    /** What the request costs, from its own bytes: its record keeps nothing but what is signed. */
    private suspend fun summaryOrNull(): SignSummary? = try {
        request?.let { request -> signer.read(request.transition).let { describe(it.transition, it.namedKeys) } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** "Check again" and "Try again": resumes a stored request, or starts over when no copy can be out. */
    fun retry() {
        // The job, not only the state: a second tap can come before the first one shows.
        if (job?.isActive == true || _uiState.value.isWorking) return
        val end = _uiState.value.end ?: return
        val request = request ?: return
        launchWork {
            val scope = wallet.scope()
            val record = processor.find(scope, request.transition)
            if (record != null) {
                resume(record)
            } else if (end == SignEnd.Pending || end == SignEnd.RecordsUnavailable) {
                // The record is gone, as after a wallet reset. That settles nothing while a copy may be out.
                processor.refusal(scope, request.transition)?.let { finish(endFor(it.result)) }
            } else {
                startOver()
            }
        }
    }

    private suspend fun startOver() {
        review = null
        wasApproved = false
        _uiState.update { it.copy(review = null, step = SignStep.REVIEW, end = null, note = null) }
        checkRequest()
    }

    /** "Switch to <name>": the identity becomes the one that signs, and the request is checked again for it. */
    fun switchIdentity() {
        val end = _uiState.value.end as? SignEnd.OtherIdentity ?: return
        if (job?.isActive == true) return
        launchWork {
            wallet.switchTo(end.requestedId)
            startOver()
        }
    }

    private suspend fun resume(record: SignRecord) = resuming {
        try {
            finish(endFor(processor.resume(record)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Only the store throws here, and it can no longer say whether a copy is out.
            finish(SignEnd.RecordsUnavailable)
        }
    }

    private suspend fun <T> resuming(block: suspend () -> T): T {
        _uiState.update { it.copy(isResuming = true) }
        return try {
            block()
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
        val isDeclined = state.end == null && state.review != null && state.step == SignStep.REVIEW
        if (isDeclined) analytics.declined()
        val declinedUrl = returnLink?.takeIf { isDeclined }?.withStatus(SignStatus.DECLINED)
        _uiState.update { it.copy(declinedReturnUrl = declinedUrl, isClosed = declinedUrl == null) }
    }

    fun onReturnPromptClosed() {
        _uiState.update { it.copy(declinedReturnUrl = null, isClosed = true) }
    }

    /** The address "Return to <host>" opens, or null when there is none to offer. */
    fun returnUrl(): String? = _uiState.value.end?.status?.let { returnLink?.withStatus(it) }

    private suspend fun finish(end: SignEnd, note: SignNote? = null) {
        expiryJob?.cancel()
        val shown = when {
            end is SignEnd.WrongIdentity -> named(end)
            end is SignEnd.OtherIdentity -> end.copy(requestedName = wallet.username(end.requestedId))
            end is SignEnd.NotEnoughCredits && end.topUp == null -> withTopUp(end)
            else -> end
        }
        log.info("dashpay sign: {}", end.javaClass.simpleName)
        _uiState.update { it.copy(end = shown, note = note) }
    }

    private suspend fun withTopUp(end: SignEnd.NotEnoughCredits): SignEnd {
        val request = request ?: return end
        val record = processor.find(wallet.scope(), request.transition) ?: return end
        val balance = wallet.balance(record.identityId) ?: return end
        val summary = summaryOrNull() ?: return end
        val offer = topUps.offer(record.identityId, summary.cost, balance) ?: return end
        return SignEnd.NotEnoughCredits(offer, offer.preselected, summary.approval(offer))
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

    /** [identityId] is held by this wallet, so it can be switched to. */
    private suspend fun requireActive(identityId: String) {
        if (wallet.activeIdentityId() != identityId) throw RefusedException(SignEnd.OtherIdentity(identityId))
    }

    private suspend fun finishWith(error: Exception) = refuse(endFor(error))

    /** Ends a request before anything was sent for it. */
    private suspend fun refuse(end: SignEnd) {
        if (!wasApproved) analytics.refused(end)
        finish(end)
    }

    /** The user knows the two identities by name rather than by id. */
    private suspend fun named(end: SignEnd.WrongIdentity): SignEnd = coroutineScope {
        val requested = async { wallet.username(end.requestedId) }
        val active = async { wallet.username(end.activeId) }
        end.copy(requestedName = requested.await(), activeName = active.await())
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
            refuse(end)
        }
    }

    private fun minutesLeft(request: SignRequest): Int =
        ((request.expiresAt * 1000 - clock() + 59_999) / 60_000).toInt().coerceAtLeast(0)
}

/** The checks right before the signature found the wallet locked; the approval has to be given again. */
private class WalletLockedException : Exception("Wallet locked")

private class TopUpNotSentException : Exception("Top-up not sent")

private class RefusedException(val end: SignEnd) : Exception(end.javaClass.simpleName)

internal fun endFor(result: SubmitResult): SignEnd = when (result) {
    is SubmitResult.Confirmed -> if (result.alreadyDone) SignEnd.AlreadyDone else SignEnd.Confirmed
    is SubmitResult.Pending -> SignEnd.Pending
    SubmitResult.NotSent -> SignEnd.NotSent
    SubmitResult.Stale -> SignEnd.Stale
    SubmitResult.InsufficientCredits -> SignEnd.NotEnoughCredits()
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
