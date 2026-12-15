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
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddress
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddressProvider
import de.schildbach.wallet.service.platform.sdk.ContactPaymentTarget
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
     * when they have sent us a contact request, otherwise there is no address to pay.
     */
    suspend fun lookupUserId(userId: String): PayeeLookup = PayeeLookup.Unavailable
}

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
 * Usernames are compared as DPNS compares them ([Names.normalizeString]). Fail-closed: when the
 * local data (our identity included) or the network search cannot be read, or a contact's
 * address cannot be resolved, the answer is [PayeeLookup.Unavailable] and nothing is paid, never
 * the link's address instead.
 */
class ContactPayeeLookup internal constructor(
    private val hasIdentity: suspend () -> Boolean,
    private val ownUsername: suspend () -> String?,
    private val localUser: suspend (normalizedUsername: String) -> UsernameSearchResult?,
    private val localUserById: suspend (userId: String) -> UsernameSearchResult?,
    private val networkUser: suspend (username: String) -> UsernameSearchResult?,
    private val contactTarget: suspend (contact: UsernameSearchResult) -> ContactPaymentTarget,
    private val nextAddress: suspend (target: ContactPaymentTarget) -> ContactPaymentAddress?,
    private val normalize: (String) -> String = Names::normalizeString
) : ContactPayeeResolver {
    @Inject
    constructor(
        platformRepo: PlatformRepo,
        identityRepository: IdentityRepository,
        identityConfig: BlockchainIdentityConfig,
        contactRequestDao: DashPayContactRequestDao,
        addressProvider: ContactPaymentAddressProvider
    ) : this(
        // IdentityRepository.hasIdentity reads the stored id as absent when the store cannot be
        // read, which would pay the link's address: read it again, throwing on that failure.
        hasIdentity = {
            identityRepository.hasIdentity() ||
                identityConfig.getPreservingErrors(BlockchainIdentityConfig.IDENTITY_ID) != null
        },
        ownUsername = { if (identityRepository.hasUsername()) identityRepository.getUsername() else null },
        localUser = platformRepo::localContactByNormalizedUsername,
        localUserById = platformRepo::getLocalUserDataByUserId,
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
            // Never the username or the link: only that the read failed.
            log.warn("contact lookup for a payment link failed; nothing is paid until it is read", e)
            return PayeeLookup.Unavailable
        }
        if (local?.requestReceived == true) return contactOf(local)
        return local?.let { PayeeLookup.NotContact(it) } ?: fromNetwork(username)
    }

    override suspend fun lookupUserId(userId: String): PayeeLookup {
        val local = try {
            if (!hasIdentity()) return PayeeLookup.NotContact(null)
            localUserById(userId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("contact lookup by id failed; nothing is paid until it is read", e)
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
            log.warn("a contact's payment address could not be resolved; nothing is paid", e)
            null
        }
        return address?.let { PayeeLookup.Contact(contact, it) } ?: PayeeLookup.Unavailable
    }

    /**
     * The user as the network search finds them, when the local profiles did not. The search
     * attaches the contact requests this wallet holds, so a contact whose profile is not stored
     * yet is still found to be one ([UsernameSearchResult.requestReceived]) and paid at their
     * contact address, as the older Send screen does (SendCoinsViewModel.loadUserDataByUsername).
     */
    private suspend fun fromNetwork(username: String): PayeeLookup {
        val profile = try {
            networkUser(username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not a contact as far as the local data says, but the search is what finds a contact
            // whose profile is not stored yet: the link's address is not paid until it is read.
            log.warn("profile search for a payment link's user failed; nothing is paid until it is read", e)
            return PayeeLookup.Unavailable
        }
        if (profile?.requestReceived == true) return contactOf(profile)
        return PayeeLookup.NotContact(profile)
    }
}
