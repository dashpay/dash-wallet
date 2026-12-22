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

import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.ResolvedUsername
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.service.platform.sdk.decodeIdentityId
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.boundedSdkPlatformQuery
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.dash.wallet.common.util.retryReadErrors
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** Bytes of a raw Orchard address, as a DashPay profile publishes it. */
private const val SHIELDED_ADDRESS_BYTES = 43

/**
 * Whether the recipient can be paid on Core from the pay choice (MO-1244): whenever the wallet
 * holds their contact request to us, which carries the key material Core pays them with — an
 * established contact or an incoming request, as the Core payment itself decides. Anyone else (a
 * non-contact, or any recipient of a payer without an identity, MO-1245) is never offered Core.
 * Read from the contacts the wallet holds when the choice opens.
 */
sealed interface CoreAvailability {
    data object Checking : CoreAvailability

    data object Available : CoreAvailability

    /** The wallet holds no contact request from them: Core has nothing to pay them at, and its row is hidden. */
    data object NotOffered : CoreAvailability

    /** The local read failed: unknown, so Core is not offered. */
    data object CouldNotCheck : CoreAvailability
}

/** Why a shielded payment to the recipient cannot be chosen now. */
enum class ShieldedUnavailableReason {
    /** Platform holds no such username (its search answered with no exact match). */
    USERNAME_NOT_FOUND,

    /** The contact's profile, read from Platform, publishes no (valid) shielded address. */
    NOT_PUBLISHED,

    /** The contact's username now belongs to another identity. */
    USERNAME_MOVED,

    /** An earlier shielded payment to this recipient may still execute. */
    EARLIER_PAYMENT_PENDING,

    /** The contact has no username the review could resolve. */
    USERNAME_UNKNOWN
}

/**
 * Whether a contact can be paid privately from the pay choice (MO-1244), decided on each opening
 * from a fresh read of the contact's profile and the SDK's tip review; never from the contact
 * list cache. A failed read is [CouldNotCheck], never "has not published".
 */
sealed interface ShieldedAvailability {
    data object Checking : ShieldedAvailability

    /**
     * Payable: the review, made on the SDK wallet it names, for the selected contact
     * [contactUserId]. The later amount and confirm screens take it from here.
     */
    data class Available(val tipReview: ContactTipReview, val contactUserId: String) : ShieldedAvailability {
        override fun toString(): String = "Available(<redacted>)"
    }

    data class Unavailable(val reason: ShieldedUnavailableReason) : ShieldedAvailability

    /** The read failed or did not finish within the deadline: offer Check again. */
    data object CouldNotCheck : ShieldedAvailability
}

/**
 * The profile read's verdict before the tip review: [ShieldedUnavailableReason.NOT_PUBLISHED]
 * when Platform holds no profile, or one without a 43-byte shielded address (a published
 * address of another size can never be paid); null when the review should decide.
 */
internal fun shieldedPrecheck(profile: OwnProfileRead?): ShieldedAvailability? {
    val address = profile?.shieldedAddress
    return if (address == null || address.size != SHIELDED_ADDRESS_BYTES) {
        ShieldedAvailability.Unavailable(ShieldedUnavailableReason.NOT_PUBLISHED)
    } else {
        null
    }
}

/**
 * The tip review's answer: payable unless an earlier payment is unresolved. A null review (the
 * shielded runtime is not ready) is unknown.
 */
internal fun shieldedAvailabilityOf(review: ContactTipReview?, contactUserId: String): ShieldedAvailability = when {
    review == null -> ShieldedAvailability.CouldNotCheck
    review.review.unresolved -> ShieldedAvailability.Unavailable(ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING)
    else -> ShieldedAvailability.Available(review, contactUserId)
}

/**
 * A refused review. Only the name-moved refusal is typed in this SDK build; every other failure
 * (a `WalletOperation` with Rust's reason, recovery errors, network and proof failures) could not
 * be checked. Never maps a failure to "not published".
 */
internal fun shieldedAvailabilityOf(error: Throwable): ShieldedAvailability = when (error) {
    is DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch ->
        ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_MOVED)
    else -> ShieldedAvailability.CouldNotCheck
}

/**
 * Core is offered exactly when the Core payment can pay the contact: when we hold their contact
 * request ([UsernameSearchResult.requestReceived]), the rule of
 * [de.schildbach.wallet.ui.payments.send.ContactPayeeLookup.lookupUserId] and
 * `SendCoinsViewModel.handleDashIdentity`. A missing local contact is not one.
 */
internal fun coreAvailabilityOf(contact: UsernameSearchResult?): CoreAvailability =
    if (contact?.requestReceived == true) {
        CoreAvailability.Available
    } else {
        CoreAvailability.NotOffered
    }

/**
 * The contact [userId] as the wallet holds it, for [coreAvailabilityOf] and [reviewContactIdOf].
 * Whether they are a contact comes from the contact requests held, never from whether their
 * profile is cached: during a restore or a contact sync the requests are stored before the
 * profiles are fetched. With the profile cached, the [cached] read
 * ([PlatformRepo.getLocalUserDataByUserId]) answers as before. Without it, a request THEY wrote
 * ([requestsFrom], the Core rule's request) makes them a contact all the same, shown by the
 * [username] the choice already has; the request we wrote them ([requestsTo]) is attached the way
 * [PlatformRepo.loadContactRequestsAndReturn] attaches it. Null when we hold no request from them
 * and no profile. A failed read throws (the caller's "could not be checked").
 */
internal suspend fun localContactOf(
    userId: String,
    username: String,
    cached: suspend (userId: String) -> UsernameSearchResult?,
    requestsFrom: suspend (userId: String) -> List<DashPayContactRequest>,
    requestsTo: suspend (toUserId: String) -> List<DashPayContactRequest>
): UsernameSearchResult? {
    cached(userId)?.let { return it }
    val received = requestsFrom(userId).firstOrNull() ?: return null
    val sent = requestsTo(userId).firstOrNull()
    return UsernameSearchResult(username, DashPayProfile(userId, username), sent, received)
}

/**
 * The contact identity id the tip review gets: the recipient's own [userId] only when the wallet
 * holds their request ([UsernameSearchResult.requestReceived], the Core rule), so the SDK refuses
 * a name that moved to someone else; null for anyone else.
 */
internal fun reviewContactIdOf(userId: String, contact: UsernameSearchResult?): String? =
    userId.takeIf { contact?.requestReceived == true }

/**
 * A non-contact's name check before the profile read: the name must still resolve to the
 * identity that was picked ([userId]). Not found when Platform holds no such name; could not be
 * checked when it now resolves to someone else (the profile shown was another identity's).
 * Null when it matches.
 */
internal fun nonContactNameCheck(resolved: ResolvedUsername?, userId: String): ShieldedAvailability? = when {
    resolved == null -> ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_NOT_FOUND)
    resolved.identityId != userId -> ShieldedAvailability.CouldNotCheck
    else -> null
}

/**
 * The tip review's recipient must be the identity the name resolved to; otherwise the name
 * changed hands during the check, which could not be checked. Used for non-contacts, for whom
 * the SDK has no contact id to compare.
 */
internal fun reviewMatchesRecipient(review: ContactTipReview, resolvedIdentityId: String): Boolean {
    val resolved = decodeIdentityId(resolvedIdentityId) ?: return false
    return review.review.recipient.identityId.contentEquals(resolved)
}

/**
 * Whether picking a contact opens the pay choice: only where Platform is supported and the
 * shielded runtime is on ([DashPayConfig.USE_KOTLIN_SDK_SHIELDED]). Otherwise, and when the flag
 * cannot be read (null), the contact is paid on Core straight away, exactly as before.
 */
internal fun contactPayChoiceEnabled(supportsPlatform: Boolean, shieldedFlag: Boolean?): Boolean =
    supportsPlatform && shieldedFlag == true

/**
 * One opening of the pay choice at a time, per host (Send to username, a profile's Pay). A tap
 * claims the opening synchronously ([tryClaim]) before the host suspends to read the gate, so a
 * second tap while the first is still deciding does nothing, instead of both queueing a sheet.
 * The host releases it ([release]) once the sheet is shown or the contact was paid on Core. Main
 * thread only, like the taps it guards.
 */
class ContactPayChoiceOpening {
    private var claimed = false

    /** True when this tap may open the choice; false while another opening is in progress. */
    fun tryClaim(): Boolean {
        if (claimed) return false
        claimed = true
        return true
    }

    fun release() {
        claimed = false
    }
}

/** Reads [contactPayChoiceEnabled]'s inputs for the entry points (Send to username, a profile's Pay). */
class ContactPayChoiceGate @Inject constructor(private val dashPayConfig: DashPayConfig) {
    suspend fun isEnabled(): Boolean {
        if (!Constants.SUPPORTS_PLATFORM) return false
        val flag = try {
            dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_SHIELDED)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("failed to read the shielded flag; paying contacts on Core: {}", e.javaClass.simpleName)
            null
        }
        return contactPayChoiceEnabled(supportsPlatform = true, shieldedFlag = flag)
    }

    /**
     * [isEnabled] as it changes: follows the shielded flag, so a flag turned on (or a first read
     * that failed) is picked up without reopening the screen. A failed read emits false (pay
     * choices off, everything as before) and the read is retried.
     */
    fun observeEnabled(): Flow<Boolean> {
        if (!Constants.SUPPORTS_PLATFORM) return flowOf(false)
        return dashPayConfig.observePreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED)
            .map { flag -> contactPayChoiceEnabled(supportsPlatform = true, shieldedFlag = flag) }
            .retryReadErrors(false) { e, _ ->
                log.warn("failed to read the shielded flag; paying contacts on Core: {}", e.javaClass.simpleName)
            }
            .distinctUntilChanged()
    }

    companion object {
        private val log = LoggerFactory.getLogger(ContactPayChoiceGate::class.java)
    }
}

/** What the pay choice reads: the held contact, the contact's profile on Platform, the tip review. */
class ContactPayChoiceRepository internal constructor(
    private val platformRepo: PlatformRepo,
    private val contactRequestDao: DashPayContactRequestDao,
    private val sdkProfileQueries: SdkProfileQueries,
    private val sdkUsernameQueries: SdkUsernameQueries,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val reviewTimeoutMs: Long
) {
    @Inject
    constructor(
        platformRepo: PlatformRepo,
        contactRequestDao: DashPayContactRequestDao,
        sdkProfileQueries: SdkProfileQueries,
        sdkUsernameQueries: SdkUsernameQueries,
        shieldedBalanceService: ShieldedBalanceService
    ) : this(
        platformRepo,
        contactRequestDao,
        sdkProfileQueries,
        sdkUsernameQueries,
        shieldedBalanceService,
        ContactPayChoiceViewModel.READ_DEADLINE_MS
    )

    /**
     * The contact as the wallet holds it ([localContactOf]): decided by the contact requests held,
     * whether or not their profile is cached yet, with [username] standing in for a profile not
     * cached. Throws when the read fails.
     */
    suspend fun localContact(userId: String, username: String): UsernameSearchResult? =
        withContext(Dispatchers.IO) {
            localContactOf(
                userId,
                username,
                cached = platformRepo::getLocalUserDataByUserId,
                requestsFrom = contactRequestDao::loadToOthers,
                requestsTo = contactRequestDao::loadFromOthers
            )
        }

    /** The identity [username] resolves to now ([SdkUsernameQueries.resolveUsername]); null when not found, throws on failure. */
    suspend fun resolveUsername(username: String): ResolvedUsername? =
        withContext(Dispatchers.IO) { sdkUsernameQueries.resolveUsername(username) }

    /** The contact's profile as Platform has it now ([SdkProfileQueries.currentProfile]); throws on failure. */
    suspend fun currentProfile(userId: String): OwnProfileRead? =
        withContext(Dispatchers.IO) { sdkProfileQueries.currentProfile(userId) }

    /**
     * [ShieldedBalanceService.reviewShieldedTip]; null when the shielded runtime is not already
     * ready (the review never brings it up), or when no answer came within [reviewTimeoutMs]. The
     * review ends in a blocking native call that cancellation cannot interrupt, so it runs outside
     * the caller's job ([boundedSdkPlatformQuery]): the caller stops waiting at the deadline, or
     * when it is cancelled, and a late answer is dropped. The abandoned call only reads.
     */
    suspend fun reviewShieldedTip(username: String, contactUserId: String?): ContactTipReview? =
        boundedSdkPlatformQuery("payChoice.reviewShieldedTip", reviewTimeoutMs) {
            shieldedBalanceService.reviewShieldedTip(username, contactUserId)
        }?.orElse(null)
}
