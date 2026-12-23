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

package de.schildbach.wallet.ui.payments.send

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddress
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddressProvider
import de.schildbach.wallet.service.platform.sdk.ContactPaymentTarget
import de.schildbach.wallet.service.platform.sdk.safeErrorSummary
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import kotlinx.coroutines.CancellationException
import org.dashj.platform.sdk.platform.Names
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** What the DashPay username a Core payment link names (`user=`) means for that payment. */
sealed class PayeeLookup {
    /**
     * A contact: they have sent this wallet a contact request. The payment goes to their DIP-15
     * contact [address], never to the address in the link, and the screens show [userData]'s
     * name instead of an address.
     */
    data class Contact(val userData: UsernameSearchResult, val address: ContactPaymentAddress) : PayeeLookup() {
        override fun toString(): String = "Contact(<redacted>)"
    }

    /**
     * Not a contact who wrote to us (or no lookup applies: no identity of ours, our own
     * username): the link's own address is paid. [userData] is the user's profile when it was
     * found, offered after the payment ([de.schildbach.wallet.ui.dashpay.DashPayUserBottomSheet]).
     */
    data class NotContact(val userData: UsernameSearchResult?) : PayeeLookup() {
        override fun toString(): String = "NotContact(profile=${userData != null})"
    }

    /** The local contact data could not be read, or the contact's address not resolved: nothing is paid. */
    object Unavailable : PayeeLookup() {
        override fun toString(): String = "Unavailable"
    }
}

/** Resolves who a payment goes to for External Send ([PayeeLookup]). */
fun interface ContactPayeeResolver {
    /** A payment link's DashPay username (`user=`). */
    suspend fun lookup(username: String): PayeeLookup

    /**
     * A contact chosen by their identity id (the profile sheet's Pay): a [PayeeLookup.Contact]
     * when they have sent us a contact request, otherwise there is no address to pay. Whether
     * they are a contact is decided by the requests held ([localContactOf]), whether or not their
     * profile is cached yet; [username], when the caller has it, names a contact whose profile
     * is not cached.
     */
    suspend fun lookupUserId(userId: String, username: String? = null): PayeeLookup = PayeeLookup.Unavailable
}

/**
 * The contact [userId] as the wallet holds it: the one rule both the pay choice's Core row
 * ([de.schildbach.wallet.ui.payments.contact.coreAvailabilityOf]) and the Core payment itself
 * ([ContactPayeeLookup.lookupUserId]) go by, so Core is offered exactly when External Send can
 * pay it. Whether they are a contact comes from the contact requests held, never from whether
 * their profile is cached: during a restore or a contact sync the requests are stored before the
 * profiles are fetched. With the profile cached, the [cached] read
 * ([PlatformRepo.getLocalUserDataByUserId]) answers as before. Without it, a request THEY wrote
 * ([requestsFrom], the Core rule's request) makes them a contact all the same, under a stand-in
 * profile named [username] (blank when the caller has no name: [isStandInWithoutName]); the
 * request we wrote them ([requestsTo]) is attached the way
 * [PlatformRepo.loadContactRequestsAndReturn] attaches it. Null when we hold no request from them
 * and no profile. A failed read throws (the caller's "could not be checked" / retry).
 */
internal suspend fun localContactOf(
    userId: String,
    username: String?,
    cached: suspend (userId: String) -> UsernameSearchResult?,
    requestsFrom: suspend (userId: String) -> List<DashPayContactRequest>,
    requestsTo: suspend (toUserId: String) -> List<DashPayContactRequest>
): UsernameSearchResult? {
    cached(userId)?.let { return it }
    val received = requestsFrom(userId).firstOrNull() ?: return null
    val sent = requestsTo(userId).firstOrNull()
    val name = username.orEmpty()
    return UsernameSearchResult(name, DashPayProfile(userId, name), sent, received)
}

/**
 * A [localContactOf] stand-in for a contact whose profile is not cached and whose name the
 * caller did not have: no name to show, nor a profile to offer.
 */
internal val UsernameSearchResult.isStandInWithoutName: Boolean
    get() = dashPayProfile.username.isBlank()

/**
 * [ContactPayeeResolver] over the wallet's DashPay data, as the older Send screen resolved a
 * `user=` link (SendCoinsViewModel.checkIdentity / handleDashIdentity):
 *  - without an identity of ours, or for our own username, nothing is looked up: the link's
 *    address is paid;
 *  - a user who has sent us a contact request is a [PayeeLookup.Contact], paid at the next
 *    unused address of the channel they opened to us
 *    ([ContactPaymentAddressProvider.nextAddress]);
 *  - anyone else is a [PayeeLookup.NotContact], with their profile from the local data or, failing
 *    that, the network. A user the network search finds to have sent us a request is a contact
 *    all the same (their profile may not be stored yet), so a search that fails cannot say they
 *    are not one: [PayeeLookup.Unavailable]. An empty search only loses the profile sheet.
 *
 * A username whose profile is not cached is resolved on the network to an identity id, and that id
 * is then classified by the same rule as [lookupUserId] ([localContactOf]: the requests held, not
 * the profile cache), so a link naming a contact whose profile a restore has not fetched yet still
 * pays through the contact channel.
 *
 * Usernames are compared as DPNS compares them ([Names.normalizeString]). Fail-closed: when the
 * local data (our identity included) or the network search cannot be read, or a contact's
 * address cannot be resolved, the answer is [PayeeLookup.Unavailable] and nothing is paid, never
 * the link's address instead.
 */
class ContactPayeeLookup internal constructor(
    private val hasIdentity: suspend () -> Boolean,
    private val ownUsername: suspend () -> String?,
    private val localUser: suspend (normalizedUsername: String) -> UsernameSearchResult?,
    /** [localContactOf]: the contact by id, decided by the requests held, profile cached or not. */
    private val localContactById: suspend (userId: String, username: String?) -> UsernameSearchResult?,
    private val networkUser: suspend (username: String) -> UsernameSearchResult?,
    private val contactTarget: suspend (contact: UsernameSearchResult) -> ContactPaymentTarget,
    private val nextAddress: suspend (target: ContactPaymentTarget) -> ContactPaymentAddress?,
    private val normalize: (String) -> String = Names::normalizeString
) : ContactPayeeResolver {
    @Inject
    constructor(
        platformRepo: PlatformRepo,
        identityRepository: IdentityRepository,
        contactRequestDao: DashPayContactRequestDao,
        addressProvider: ContactPaymentAddressProvider
    ) : this(
        // Not hasIdentity, which reads a stored id it cannot read as absent: that would pay the
        // link's address.
        hasIdentity = identityRepository::hasIdentityPreservingErrors,
        ownUsername = { if (identityRepository.hasUsername()) identityRepository.getUsername() else null },
        localUser = platformRepo::localContactByNormalizedUsername,
        localContactById = { userId, username ->
            localContactOf(
                userId,
                username,
                cached = platformRepo::getLocalUserDataByUserId,
                requestsFrom = contactRequestDao::loadToOthers,
                requestsTo = contactRequestDao::loadFromOthers
            )
        },
        networkUser = { username ->
            identityRepository.searchUsernames(username, onlyExactUsername = true)
                .firstOrNull { Names.normalizeString(it.username) == Names.normalizeString(username) }
        },
        contactTarget = { contact -> contactTargetOf(contact, contactRequestDao) },
        nextAddress = addressProvider::nextAddress
    )

    companion object {
        private val log = LoggerFactory.getLogger(ContactPayeeLookup::class.java)

        /**
         * The channel a contact's payment goes on: the newest request THIS contact addressed to
         * us (it carries the xpub for our shared chain), as SendCoinsViewModel.handleDashIdentity
         * picks it. Only for a [UsernameSearchResult.requestReceived] contact.
         */
        internal suspend fun contactTargetOf(
            contact: UsernameSearchResult,
            contactRequestDao: DashPayContactRequestDao
        ): ContactPaymentTarget {
            val received = requireNotNull(contact.fromContactRequest) { "not a contact who wrote to us" }
            val ourUserId = received.toUserId
            val request = contactRequestDao.loadToOthers(contact.dashPayProfile.userId)
                .filter { it.toUserId == ourUserId }
                .maxByOrNull { it.timestamp }
                ?: received
            return ContactPaymentTarget(
                ourUserId = ourUserId,
                contactUserId = contact.dashPayProfile.userId,
                accountReference = request.accountReference
            )
        }
    }

    override suspend fun lookup(username: String): PayeeLookup {
        val normalized = normalize(username)
        val local = try {
            if (!hasIdentity()) return PayeeLookup.NotContact(null)
            if (ownUsername()?.let(normalize) == normalized) return PayeeLookup.NotContact(null)
            localUser(normalized)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never the username or the link, nor a message that may quote them: only what failed.
            log.warn(
                "contact lookup for a payment link failed; nothing is paid until it is read ({})",
                safeErrorSummary(e)
            )
            return PayeeLookup.Unavailable
        }
        if (local?.requestReceived == true) return contactOf(local)
        return local?.let { PayeeLookup.NotContact(it) } ?: fromNetwork(username)
    }

    override suspend fun lookupUserId(userId: String, username: String?): PayeeLookup {
        val local = try {
            if (!hasIdentity()) return PayeeLookup.NotContact(null)
            localContactById(userId, username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("contact lookup by id failed; nothing is paid until it is read ({})", safeErrorSummary(e))
            return PayeeLookup.Unavailable
        }
        if (local?.requestReceived == true) return contactOf(local)
        // Not (or no longer) a contact who wrote to us: there is no contact address to pay.
        return PayeeLookup.NotContact(local)
    }

    private suspend fun contactOf(contact: UsernameSearchResult): PayeeLookup {
        val address = try {
            nextAddress(contactTarget(contact))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("a contact's payment address could not be resolved; nothing is paid ({})", safeErrorSummary(e))
            null
        }
        return address?.let { PayeeLookup.Contact(contact, it) } ?: PayeeLookup.Unavailable
    }

    /**
     * A username the profile cache does not hold: found on the network, then classified by the
     * identity id it names, by the requests held ([localContactById], the [lookupUserId] rule).
     * A contact keeps the network profile for its name and picture, with the requests read
     * locally (the channel is chosen from those). A failed search or a failed read of the
     * requests is [PayeeLookup.Unavailable], never the link's address.
     */
    private suspend fun fromNetwork(username: String): PayeeLookup {
        val found = try {
            networkUser(username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not a contact as far as the local profiles say, but the search is what finds a contact
            // whose profile is not stored yet: the link's address is not paid until it is read.
            log.warn(
                "profile search for a payment link's user failed; nothing is paid until it is read ({})",
                safeErrorSummary(e)
            )
            return PayeeLookup.Unavailable
        } ?: return PayeeLookup.NotContact(null)
        val held = try {
            localContactById(found.dashPayProfile.userId, found.username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(
                "contact lookup for a payment link's user failed; nothing is paid until it is read ({})",
                safeErrorSummary(e)
            )
            return PayeeLookup.Unavailable
        }
        if (held?.requestReceived == true) {
            return contactOf(
                UsernameSearchResult(
                    found.username,
                    found.dashPayProfile,
                    held.toContactRequest,
                    held.fromContactRequest
                )
            )
        }
        return PayeeLookup.NotContact(found)
    }
}
