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
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * Whether a payment link should go to the contact payment flow (the older Send screen) rather
 * than the external send: a `dash:` link to a Core address naming a DashPay user ([coreUriUsername])
 * who has sent this wallet a contact request. Only then does that flow change the payment: it
 * pays the contact's DIP-15 contact address instead of the link's (SendCoinsViewModel.checkIdentity
 * and handleDashIdentity). Any other link, or a username that is unknown, this wallet's own or
 * not a contact who wrote to us, is an external send to the link's address.
 *
 * Local data only, as the older screen reads it first ([PlatformRepo.getLocalUserDataByUsername]):
 * nothing is fetched while a scan is routed. A failed read is "no": the external send pays the
 * link's own address, rather than a routing step blocking the payment.
 */
class ContactPayeeLookup(
    private val sentUsContactRequest: suspend (username: String) -> Boolean,
    private val network: AddressNetwork
) {
    @Inject
    constructor(platformRepo: PlatformRepo, identityRepository: IdentityRepository) : this(
        sentUsContactRequest = { username ->
            identityRepository.hasIdentity() &&
                !(identityRepository.hasUsername() && identityRepository.getUsername() == username) &&
                platformRepo.getLocalUserDataByUsername(username)?.requestReceived == true
        },
        network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id)
    )

    private companion object {
        private val log = LoggerFactory.getLogger(ContactPayeeLookup::class.java)
    }

    /** Whether [input] goes to the contact payment flow; see the class comment. */
    suspend fun paysContact(input: String): Boolean {
        val username = coreUriUsername(input, network) ?: return false
        return try {
            sentUsContactRequest(username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never the username or the link: only that the read failed.
            log.warn("contact lookup for a scanned link failed; sending to its address", e)
            false
        }
    }
}
