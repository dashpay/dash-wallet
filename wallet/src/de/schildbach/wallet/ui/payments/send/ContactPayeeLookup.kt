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

import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.coreUriUsername
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import kotlinx.coroutines.CancellationException
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dashj.platform.sdk.platform.Names
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * Whether a payment link goes to the contact payment flow (the older Send screen) rather than
 * the external send: a `dash:` link to a Core address naming a DashPay user ([coreUriUsername])
 * who has sent this wallet a contact request. That flow pays the contact's DIP-15 contact
 * address instead of the link's (SendCoinsViewModel.checkIdentity and handleDashIdentity).
 *
 * Usernames are compared as DPNS compares them ([Names.normalizeString]): a link may carry the
 * normalized label while the contact's profile keeps the display label, or the other way round.
 *
 * Fail-closed: only a confirmed "not a contact who wrote to us" (no identity of ours, our own
 * username, an unknown name, or no request received) makes the link an external send to its
 * own address. When the local data cannot be read, the link goes to the older screen, which
 * resolves the username itself (locally, then on the network), as every `user=` link did
 * before External Send existed. The link's address is never paid on a failed read.
 *
 * Local data only ([PlatformRepo.getLocalUserDataByUsername]): nothing is fetched while a link
 * is routed.
 */
class ContactPayeeLookup(
    private val sentUsContactRequest: suspend (username: String) -> Boolean,
    private val network: AddressNetwork
) {
    @Inject
    constructor(platformRepo: PlatformRepo, identityRepository: IdentityRepository) : this(
        sentUsContactRequest = { username ->
            val normalized = Names.normalizeString(username)
            identityRepository.hasIdentity() &&
                !(
                    identityRepository.hasUsername() &&
                        identityRepository.getUsername()?.let(Names::normalizeString) == normalized
                    ) &&
                platformRepo.localContactByNormalizedUsername(normalized)?.requestReceived == true
        },
        network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)
    )

    private companion object {
        private val log = LoggerFactory.getLogger(ContactPayeeLookup::class.java)
    }

    /**
     * Whether [input] goes to the contact payment flow: a contact who wrote to us, or a link
     * naming a user whose status could not be read. See the class comment.
     */
    suspend fun takesContactFlow(input: String): Boolean {
        val username = coreUriUsername(input, network) ?: return false
        return try {
            sentUsContactRequest(username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never the username or the link: only that the read failed.
            log.warn("contact lookup for a payment link failed; leaving it to the contact flow", e)
            true
        }
    }
}
