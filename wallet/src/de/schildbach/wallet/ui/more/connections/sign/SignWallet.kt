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

import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.hasInitializedIdentityScope
import de.schildbach.wallet.service.platform.sdk.DashSdkService
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.service.platform.sdk.boundWalletIdOrNull
import de.schildbach.wallet.service.platform.sdk.fetchIdentityCreditBalance
import de.schildbach.wallet.service.platform.sdk.startedWalletManager
import de.schildbach.wallet.ui.dashpay.utils.registeredLabel
import de.schildbach.wallet.ui.more.connections.DashConnectRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.Base58
import org.dashj.platform.sdk.platform.DomainDocument
import org.dashj.platform.sdk.platform.Names
import org.slf4j.LoggerFactory
import java.math.BigInteger
import javax.inject.Inject

/** An identity a request names. Both facts are missing when they could not be read. */
data class SignPerson(val username: String? = null, val isContact: Boolean = false)

/** What a request needs to know about the wallet it is opened in. */
interface SignWallet {
    /** Whether the network runs DashConnect; null when it did not answer. */
    suspend fun isAvailable(): Boolean?

    /** The wallet and network records belong to. */
    suspend fun scope(): SignScope

    /** The identity that signs requests: the one the user switched to, else the app's own. Null when there is none. */
    suspend fun activeIdentityId(): String?

    /** Makes [identityId], which this wallet holds, the one that signs requests until the user switches again. */
    suspend fun switchTo(identityId: String)

    /** The name as registered, or null when there is none or Platform did not say. */
    suspend fun username(identityId: String): String?

    suspend fun people(identityIds: List<String>): Map<String, SignPerson>

    /** In credits; null when it could not be read. */
    suspend fun balance(identityId: String): BigInteger?
}

/** Which identity the user switched to, for each wallet and network. */
interface ActiveSignerStore {
    suspend fun activeSigner(scope: SignScope): String?
    suspend fun setActiveSigner(scope: SignScope, identityId: String?)
}

class SdkSignWallet @Inject constructor(
    private val service: DashSdkService,
    private val connections: DashConnectRepository,
    private val identities: IdentityRepository,
    private val usernames: SdkUsernameQueries,
    private val contactRequests: DashPayContactRequestDao,
    private val profiles: DashPayProfileDao,
    private val activeSigner: ActiveSignerStore
) : SignWallet {
    private companion object {
        private val log = LoggerFactory.getLogger(SdkSignWallet::class.java)

        /** Names are shown when they come in time; the request can be judged without them. */
        const val NAMES_TIMEOUT_MS = 5_000L
    }

    override suspend fun isAvailable(): Boolean? = connections.isAvailable()

    override suspend fun scope(): SignScope {
        val walletId = checkNotNull(service.boundWalletIdOrNull()) { "No single bound SDK wallet" }
        return SignScope(Constants.NETWORK_PARAMETERS.id, walletId)
    }

    override suspend fun activeIdentityId(): String? {
        identities.initializationResult.filterNotNull().first().getOrThrow()
        val scope = scope()
        val held = heldIdentities(scope.walletId)
        activeSigner.activeSigner(scope)?.takeIf { it in held }?.let { return it }
        val own = if (identities.hasInitializedIdentityScope()) identities.blockchainIdentity?.uniqueIdString else null
        // An identity without a username has no record in the app, only in the SDK.
        return own ?: held.firstOrNull()
    }

    override suspend fun switchTo(identityId: String) {
        val scope = scope()
        check(identityId in heldIdentities(scope.walletId)) { "Not an identity of this wallet" }
        // The keys of an identity the app has not used yet are known but not stored for signing.
        service.ensureIdentityKeysSignable(scope.walletId, Base58.decode(identityId))
        activeSigner.setActiveSigner(scope, identityId)
    }

    /** The identities the wallet can sign for, in the order of their index. */
    private suspend fun heldIdentities(walletId: String): List<String> {
        val wallet = checkNotNull(service.startedWalletManager().wallets.value[walletId]) { "SDK wallet not loaded" }
        return wallet.inMemoryIdentityStates().filter { !it.watched }.map { Base58.encode(it.identityId) }
    }

    /**
     * From Platform: the wallet may know only the normalized form (dwmc0mpare), or a contested name the
     * identity does not hold yet.
     */
    override suspend fun username(identityId: String): String? = readOrNull("username") {
        val registered = registeredNames(identityId) ?: return@readOrNull null
        val isOwn = identities.hasInitializedIdentityScope() &&
            identities.blockchainIdentity?.uniqueIdString == identityId
        if (!isOwn) return@readOrNull registered.firstOrNull()
        val profile = identities.getLocalUserProfile()?.takeIf { it.userId == identityId }
        val known = listOfNotNull(profile?.username, identities.getUsername()).filter { it.isNotEmpty() }
        if (known.isEmpty()) registered.firstOrNull() else registeredLabel(known, registered, Names::normalizeString)
    }

    override suspend fun people(identityIds: List<String>): Map<String, SignPerson> = coroutineScope {
        val own = readOrNull("active identity") { activeIdentityId() }
        identityIds.map { id ->
            async {
                val isContact = own != null && own != id && readOrNull("contact") { isContact(own, id) } == true
                // A contact's name is stored, so it is there without the network.
                val username = withTimeoutOrNull(NAMES_TIMEOUT_MS) { username(id) }
                    ?: if (isContact) readOrNull("profile") { profiles.loadByUserId(id)?.username } else null
                id to SignPerson(username, isContact)
            }
        }.awaitAll().toMap()
    }

    /** A contact is someone who both sent a request and got one. */
    private suspend fun isContact(own: String, other: String): Boolean =
        contactRequests.loadToOthers(own).any { it.toUserId == other } &&
            contactRequests.loadFromOthers(own).any { it.userId == other }

    override suspend fun balance(identityId: String): BigInteger? = readOrNull("balance") {
        fetchIdentityCreditBalance(service, identityId)?.let { BigInteger(it.toULong().toString()) }
    }

    /** The names Platform has for [identityId], or null when it did not answer. */
    private suspend fun registeredNames(identityId: String): List<String>? =
        usernames.getDomainDocumentsByOwnerOrNull(identityId)?.map { DomainDocument(it).label }

    private suspend fun <T> readOrNull(what: String, read: suspend () -> T?): T? = try {
        read()
    } catch (e: Exception) {
        // A cancellation from inside the SDK is a failed read; only our own ends the work.
        currentCoroutineContext().ensureActive()
        log.info("dashpay sign: {} not read: {}", what, e.javaClass.simpleName)
        null
    }
}
