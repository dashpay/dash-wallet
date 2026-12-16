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
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.boundedSdkPlatformQuery
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** Bytes of a raw Orchard address, as a DashPay profile publishes it. */
private const val SHIELDED_ADDRESS_BYTES = 43

/**
 * Whether a contact can be paid on Core from the pay choice (MO-1244): whenever the wallet holds
 * the contact's request to us, which carries the key material Core pays them with — an
 * established contact or an incoming request, as the Core payment itself decides. Read from the
 * contacts the wallet holds when the choice opens.
 */
sealed interface CoreAvailability {
    data object Checking : CoreAvailability

    data object Available : CoreAvailability

    /** The wallet holds no contact request from them, so Core has nothing to pay them at. */
    data object NotEstablished : CoreAvailability

    /** The local read failed: unknown, so Core is not offered. */
    data object CouldNotCheck : CoreAvailability
}

/** Why a shielded payment to a contact cannot be chosen now. */
enum class ShieldedUnavailableReason {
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
        CoreAvailability.NotEstablished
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

    companion object {
        private val log = LoggerFactory.getLogger(ContactPayChoiceGate::class.java)
    }
}

/** What the pay choice reads: the held contact, the contact's profile on Platform, the tip review. */
class ContactPayChoiceRepository internal constructor(
    private val platformRepo: PlatformRepo,
    private val sdkProfileQueries: SdkProfileQueries,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val reviewTimeoutMs: Long
) {
    @Inject
    constructor(
        platformRepo: PlatformRepo,
        sdkProfileQueries: SdkProfileQueries,
        shieldedBalanceService: ShieldedBalanceService
    ) : this(platformRepo, sdkProfileQueries, shieldedBalanceService, ContactPayChoiceViewModel.READ_DEADLINE_MS)

    /** The contact as the wallet holds it (profile and contact requests); throws when the read fails. */
    suspend fun localContact(userId: String): UsernameSearchResult? =
        withContext(Dispatchers.IO) { platformRepo.getLocalUserDataByUserId(userId) }

    /** The contact's profile as Platform has it now ([SdkProfileQueries.currentProfile]); throws on failure. */
    suspend fun currentProfile(userId: String): OwnProfileRead? =
        withContext(Dispatchers.IO) { sdkProfileQueries.currentProfile(userId) }

    /** Store [profile] when it is newer than the held one, so the contact list shows it too. */
    suspend fun saveProfileIfNewer(profile: DashPayProfile) =
        withContext(Dispatchers.IO) { platformRepo.addOrUpdateDashPayProfile(profile) }

    /**
     * [ShieldedBalanceService.reviewShieldedTip]; null when the shielded runtime is not ready, or
     * when no answer came within [reviewTimeoutMs]. The bring-up (`bindShielded`) and the review
     * end in blocking native calls that cancellation cannot interrupt, so the call runs outside
     * the caller's job ([boundedSdkPlatformQuery]): the caller stops waiting at the deadline, or
     * when it is cancelled, and a late answer is dropped.
     */
    suspend fun reviewShieldedTip(username: String, contactUserId: String): ContactTipReview? =
        boundedSdkPlatformQuery("payChoice.reviewShieldedTip", reviewTimeoutMs) {
            shieldedBalanceService.reviewShieldedTip(username, contactUserId)
        }?.orElse(null)
}
