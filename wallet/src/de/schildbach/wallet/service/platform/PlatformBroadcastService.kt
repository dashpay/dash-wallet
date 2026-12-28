/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.service.platform

import com.google.common.base.Preconditions
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.service.DashSystemService
import de.schildbach.wallet.service.platform.sdk.CastVoteResult
import de.schildbach.wallet.service.platform.sdk.PublishedVerificationLink
import de.schildbach.wallet.service.platform.sdk.SdkDashPayWrites
import de.schildbach.wallet.service.platform.sdk.SdkIdentityVerifyWrites
import de.schildbach.wallet.service.platform.sdk.SdkMasternodeQueries
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkVoteCasting
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import org.bitcoinj.core.Context
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.KeyId
import org.bitcoinj.evolution.EvolutionContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.crypto.params.KeyParameter
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.services.analytics.AnalyticsTimer
import org.dashj.platform.dashpay.ContactRequest
import org.dashj.platform.dashpay.RetryDelayType
import org.dashj.platform.dashpay.callback.WalletSignerCallback
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import javax.inject.Inject

interface PlatformBroadcastService {
    /**
     * [avatarBytes] is the RAW avatar image, when the caller has it. Only the
     * Kotlin-SDK profile write uses it (it recomputes the avatarHash +
     * fingerprint Rust-side); the dashj path keeps using the precomputed
     * digest carried by [dashPayProfile]. Null keeps an avatar-bearing profile
     * on dashj.
     */
    suspend fun broadcastUpdatedProfile(
        dashPayProfile: DashPayProfile,
        encryptionKey: KeyParameter,
        avatarBytes: ByteArray? = null
    ): DashPayProfile
    suspend fun sendContactRequest(toUserId: String): DashPayContactRequest
    suspend fun sendContactRequest(toUserId: String, encryptionKey: KeyParameter): DashPayContactRequest

    /**
     * Publishes [url] as the verification link of [username], through the Kotlin SDK only. One
     * attempt, and the outcome is returned and never thrown:
     * [SdkWriteResult.NotBroadcast] when nothing was submitted (publishing again is safe),
     * [SdkWriteResult.Broadcast] when the document is on Platform, [SdkWriteResult.Ambiguous]
     * when it may be. [encryptionKey] only lets the wallet (re)bind to the SDK in the background.
     */
    suspend fun broadcastIdentityVerify(
        username: String,
        url: String,
        encryptionKey: KeyParameter?
    ): SdkWriteResult<PublishedVerificationLink>

    /**
     * Casts one vote per masternode and name, through the Kotlin SDK only: `voteChoices[i]` on the
     * poll for `normalizedLabels[i]`, for every masternode a key in [masternodeKeys] is the voting
     * key of. One [CastVoteResult] per vote that was attempted, in that order; none for a key
     * that controls no masternode. A failed vote is in its result, not thrown.
     */
    suspend fun broadcastUsernameVotes(
        normalizedLabels: List<String>,
        voteChoices: List<UsernameVoteChoice>,
        masternodeKeys: List<ByteArray>
    ): List<CastVoteResult>
}

class PlatformDocumentBroadcastService @Inject constructor(
    val dashSystemService: DashSystemService,
    val platform: PlatformService,
    val identityRepository: IdentityRepository,
    val platformRepo: PlatformRepo,
    val analytics: AnalyticsService,
    val walletDataProvider: WalletData,
    val platformSyncService: PlatformSyncService,
    val sdkDashPayWrites: SdkDashPayWrites,
    val sdkIdentityVerifyWrites: SdkIdentityVerifyWrites,
    val sdkWalletBinder: SdkWalletBinder,
    val sdkMasternodeQueries: SdkMasternodeQueries,
    val sdkVoteCasting: SdkVoteCasting,
    val sdkProfileQueries: SdkProfileQueries
) : PlatformBroadcastService {
    companion object {
        private val log: Logger = LoggerFactory.getLogger(PlatformDocumentBroadcastService::class.java)

        /**
         * Hard cap on the post-send reconcile fetch. The send has already
         * succeeded when this runs, so the only thing at stake is whether the
         * bookkeeping happens now or on the next contact sync — never worth
         * minutes of spinner. Propagation normally resolves in the first
         * watch attempt or two (~1-3 s).
         */
        const val SDK_SEND_RECONCILE_CAP_MS = 30_000L
    }

    @Throws(Exception::class)
    override suspend fun sendContactRequest(toUserId: String): DashPayContactRequest {
        if (walletDataProvider.wallet!!.isEncrypted) {
            // always create a SecurityGuard when it is required
            val securityGuard = SecurityGuard.getInstance()
            val password = securityGuard.retrievePassword()
            // Don't bother with DeriveKeyTask here, just call deriveKey
            val encryptionKey = walletDataProvider.wallet!!.keyCrypter!!.deriveKey(password)
            return sendContactRequest(toUserId, encryptionKey)
        }
        throw IllegalStateException("sendContactRequest doesn't support non-encrypted wallets")
    }

    @Throws(Exception::class)
    override suspend fun sendContactRequest(toUserId: String, encryptionKey: KeyParameter): DashPayContactRequest {
        // getContactIdentity (not identities.get) tolerates the legacy dashj
        // identity cache being unable to CBOR-serialize a v4.1 identity — e.g.
        // an iOS username being ACCEPTED here (accept is this reciprocal
        // sendContactRequest). identities.get fetches the identity fine but its
        // storeIdentity cache write throws "No converter for ...", losing the
        // fetched identity and aborting the accept before any broadcast (SDK or
        // dashj) is even attempted. Both branches below need this identity, so
        // recovering it uncached fixes the SDK Broadcast path and the dashj
        // fallback alike.
        val potentialContactIdentity = platform.getContactIdentity(Identifier.from(toUserId))
        // NEVER string-interpolate a legacy dashj Identity/BaseObject: its
        // toString() routes through hashCode() -> CBOR toBuffer(), which throws
        // "No converter for ..." on v4.x contract-bound identities (the exact
        // crash getContactIdentity above just recovered from). Log the id only.
        log.info("potential contact identity: ${potentialContactIdentity?.id}")
        val blockchainIdentity = identityRepository.blockchainIdentity
            ?: throw IllegalStateException("blockchain identity not available; ensure identity is loaded before calling PlatformBroadcastService.sendContactRequest")

        // Phase 3f: opportunistic background (re)bind — this call site
        // already holds the wallet decrypt key, so a bind that failed (or
        // never ran) at platform-sync start is healed here and the NEXT
        // write can take the SDK path. Fire-and-forget: never blocks or
        // fails this broadcast; inert unless a USE_KOTLIN_SDK_* flag is on.
        sdkWalletBinder.bindInBackground(WalletUnlock.EncryptionKey(encryptionKey))

        // Phase 3e/3g (docs/kotlin-sdk-migration-plan.md): DashPay write path
        // behind USE_KOTLIN_SDK_DASHPAY_WRITES (default off). This single
        // routing also covers ACCEPTING an incoming contact request — in this
        // app "accept" is exactly this reciprocal sendContactRequest (all
        // accept UI actions funnel here via SendContactRequestWorker); the
        // direction-specific bookkeeping (sending keychain + incoming DB row)
        // is done by PlatformSyncService when the incoming request is synced,
        // independent of which stack broadcasts the reciprocal. The result is
        // three-valued to keep the no-double-broadcast invariant:
        // NotBroadcast → the SDK definitively submitted nothing, run the
        // dashj path below unchanged; Broadcast → the request is on
        // Platform, reconcile local state from it and do NOT run dashj;
        // Ambiguous → surface the failure exactly like a dashj broadcast
        // failure — never retry via dashj in the same call.
        when (val sdkResult = sdkDashPayWrites.sendContactRequest(blockchainIdentity.uniqueIdString, toUserId)) {
            is SdkWriteResult.Broadcast -> {
                log.info("contact request sent via Kotlin SDK; reconciling from platform")
                // The SDK confirmed the broadcast, so the document is
                // committed and NOTHING on this reconcile path may fail or
                // stall the operation. The uncapped watch below used to grind
                // for minutes (legacy CBOR identity-cache rejections driving
                // fetch retries and repeated quorum searches) with the user
                // on a spinner — and then THROW — for a send that had
                // already succeeded.
                val document = try {
                    withTimeoutOrNull(SDK_SEND_RECONCILE_CAP_MS) {
                        platform.contactRequests.watchContactRequest(
                            Identifier.from(blockchainIdentity.uniqueIdString),
                            Identifier.from(toUserId),
                            10,
                            1000,
                            RetryDelayType.LINEAR
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("post-send reconcile fetch failed; deferring to contact sync (non-fatal)", e)
                    null
                }
                if (document != null) {
                    return finalizeSentContactRequest(
                        ContactRequest(document),
                        blockchainIdentity,
                        potentialContactIdentity!!,
                        toUserId,
                        encryptionKey
                    )
                }
                // Success-with-deferred-reconcile: the request is on Platform
                // but could not be fetched back in time. The contact sync pass
                // performs this exact bookkeeping (row insert, DIP-15 sending
                // keychain, listeners) from the fetched document — prompt it
                // and report success. The returned row is provisional, for the
                // caller's success payload (userId/toUserId) only; it is NOT
                // persisted — the persisted row must come from the real
                // document, which carries the key indices and accountReference.
                log.warn(
                    "contact request is on Platform but was not reconciled within {} ms; deferring to contact sync",
                    SDK_SEND_RECONCILE_CAP_MS
                )
                platformSyncService.requestContactUpdate()
                return DashPayContactRequest(
                    userId = blockchainIdentity.uniqueIdString,
                    toUserId = toUserId,
                    accountReference = 0,
                    encryptedPublicKey = ByteArray(0),
                    senderKeyIndex = 0,
                    recipientKeyIndex = 0,
                    timestamp = System.currentTimeMillis(),
                    encryptedAccountLabel = null,
                    autoAcceptProof = null
                )
            }
            is SdkWriteResult.Ambiguous -> {
                log.error(
                    "SDK contact request outcome ambiguous (may be broadcast); surfacing error " +
                        "without dashj retry"
                )
                throw sdkResult.cause as? Exception ?: RuntimeException(sdkResult.cause)
            }
            is SdkWriteResult.NotBroadcast -> {
                // Fall through to the unchanged dashj path.
            }
        }

        // The legacy create below signs with the identity's HIGH/AUTHENTICATION key, resolved
        // through AuthenticationKeyChain.findKeyFromPubKey — which only knows keys ISSUED on
        // the BLOCKCHAIN_IDENTITY chain. SDK-created identities that were handed to dashj via
        // the restore path have none issued (the chain has lookahead 0), so signing fails with
        // "signer callback returned 0". Backfill any missing chain keys here; this repairs
        // wallets restored before the fix in RestoreIdentityWorker and is a no-op otherwise.
        platformRepo.ensureIdentityChainKeys(blockchainIdentity.identity, encryptionKey)

        // Create Contact Request
        val timer = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_CONTACT_REQUEST_SEND)
        val cr = platform.contactRequests.create(blockchainIdentity, potentialContactIdentity!!, encryptionKey)
        timer.logTiming()
        log.info("contact request sent")

        return finalizeSentContactRequest(cr, blockchainIdentity, potentialContactIdentity, toUserId, encryptionKey)
    }

    /**
     * Post-broadcast bookkeeping shared by the dashj and Kotlin-SDK contact
     * request paths (extracted unchanged from the dashj flow): add the
     * DIP-15 receiving friendship keychain for this contact if missing,
     * refresh bloom filters, persist the request + contact profile, and
     * notify listeners.
     */
    private suspend fun finalizeSentContactRequest(
        cr: ContactRequest,
        blockchainIdentity: org.dashj.platform.dashpay.BlockchainIdentity,
        potentialContactIdentity: org.dashj.platform.dpp.identity.Identity,
        toUserId: String,
        encryptionKey: KeyParameter
    ): DashPayContactRequest {
        // add our receiving from this contact keychain if it doesn't exist
        val contact = EvolutionContact(blockchainIdentity.uniqueIdString, toUserId)

        if (!walletDataProvider.wallet!!.hasReceivingKeyChain(contact)) {
            Context.propagate(walletDataProvider.wallet!!.context)
            blockchainIdentity.addPaymentKeyChainFromContact(potentialContactIdentity, cr, encryptionKey)

            // update bloom filters now on main thread
            platformSyncService.postUpdateBloomFilters()
        }

        log.info("contact request: $cr")
        val dashPayContactRequest = DashPayContactRequest.fromDocument(cr)
        identityRepository.updateDashPayContactRequest(dashPayContactRequest) // update the database since the cr was accepted
        platformRepo.updateDashPayProfile(toUserId) // update the profile
        platformSyncService.fireContactsUpdatedListeners() // trigger listeners
        return dashPayContactRequest
    }

    override suspend fun broadcastIdentityVerify(
        username: String,
        url: String,
        encryptionKey: KeyParameter?
    ): SdkWriteResult<PublishedVerificationLink> {
        // An identity that is not loaded, or is loaded without its id yet, has published nothing.
        val ownUserId = identityRepository.blockchainIdentity?.uniqueIdStringOrNull()
            ?: return SdkWriteResult.NotBroadcast("the identity is not loaded")

        // Opportunistic background (re)bind: this call site holds the wallet decrypt key, so a
        // bind that failed (or never ran) at platform-sync start is healed here and the NEXT
        // publication can be made. Fire-and-forget, and whatever the Kotlin-SDK flags say: this
        // write has no other client, so with every flag off nothing else would bind the wallet.
        encryptionKey?.let { sdkWalletBinder.bindForSdkOnlyWriteInBackground(WalletUnlock.EncryptionKey(it)) }

        // The Kotlin SDK is the only writer. There is no second client to run when it reports
        // that nothing was sent: the caller gets that outcome and may publish again later.
        val result = sdkIdentityVerifyWrites.createForDashDomain(ownUserId, username, url)
        when (result) {
            is SdkWriteResult.Broadcast -> log.info("identity verify document sent via Kotlin SDK")
            is SdkWriteResult.Ambiguous ->
                log.error("identity verify outcome ambiguous: the document may have been broadcast")
            is SdkWriteResult.NotBroadcast -> {
                log.warn("identity verify document not published: {}", result.reason)
                // One cause is an SDK wallet that does not manage the identity after its
                // discovery retry gave up. Nothing else here would look for the identity again,
                // so ask for one more scan; the binder ignores the request in every other case.
                sdkWalletBinder.rearmIdentityDiscovery()
            }
        }
        return result
    }

    override suspend fun broadcastUsernameVotes(
        normalizedLabels: List<String>,
        voteChoices: List<UsernameVoteChoice>,
        masternodeKeys: List<ByteArray>
    ): List<CastVoteResult> {
        Preconditions.checkArgument(normalizedLabels.size == voteChoices.size)
        // Before the masternode lookup: after the cutover that lookup reads the SDK's list and
        // answers "none" while the SDK is down, which this work would report as a final failure.
        sdkVoteCasting.ensureSdkStarted()
        val votes = arrayListOf<CastVoteResult>()
        // The caller stores one entry per masternode, so a key that controls several masternodes
        // arrives once for each. Each occurrence looks up all of them: without this the second
        // would cast every vote of the first again.
        val votingKeysSeen = hashSetOf<KeyId>()
        masternodeKeys.forEach { masternodeKeyBytes ->
            val masternodeKey = ECKey.fromPrivate(masternodeKeyBytes)
            val votingKeyId = KeyId.fromBytes(masternodeKey.pubKeyHash)
            if (!votingKeysSeen.add(votingKeyId)) {
                return@forEach
            }
            // dashj first (pre-cutover behavior unchanged); once dashj sync is
            // held its masternode list is empty, so fall back to the SDK's DML
            // lookup.
            val dashjMasternodes = try {
                dashSystemService.system.masternodeListManager.masternodeList.getMasternodesByVotingKey(votingKeyId)
            } catch (e: Exception) {
                log.warn("dashj masternode-by-voting-key lookup failed; trying SDK", e)
                listOf()
            }
            val proTxHashes = if (dashjMasternodes.isNotEmpty()) {
                dashjMasternodes.map { it.proTxHash }
            } else {
                sdkMasternodeQueries.proTxHashesByVotingKey(masternodeKey.pubKeyHash)
            }
            proTxHashes.forEach { proTxHash ->
                normalizedLabels.forEachIndexed { index, normalizedLabel ->
                    val choice = voteChoices[index]
                    // The SDK derives the voter identity and the signing key from the proTxHash
                    // and the voting key, so a masternode with no voter identity on Platform is
                    // a failed vote in the result like any other, not a skipped masternode.
                    val error = try {
                        sdkVoteCasting.castVote(normalizedLabel, choice, proTxHash, masternodeKey.privKeyBytes)
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.info("vote {} on {} for masternode {} failed", choice, normalizedLabel, proTxHash, e)
                        e
                    }
                    votes.add(CastVoteResult(normalizedLabel, choice, error))
                }
            }
        }
        return votes
    }

    @Throws(Exception::class)
    override suspend fun broadcastUpdatedProfile(
        dashPayProfile: DashPayProfile,
        encryptionKey: KeyParameter,
        avatarBytes: ByteArray?
    ): DashPayProfile {
        log.info("broadcast profile")
        val blockchainIdentity = identityRepository.blockchainIdentity
            ?: throw IllegalStateException("blockchain identity not available; ensure identity is loaded before calling PlatformBroadcastService.broadcastUpdatedProfile")

        val displayName = if (dashPayProfile.displayName.isNotEmpty()) dashPayProfile.displayName else null
        val publicMessage = if (dashPayProfile.publicMessage.isNotEmpty()) dashPayProfile.publicMessage else null
        val avatarUrl = if (dashPayProfile.avatarUrl.isNotEmpty()) dashPayProfile.avatarUrl else null

        // Phase 3f: opportunistic background (re)bind while the decrypt key
        // is in scope — see sendContactRequest. Fire-and-forget; inert
        // unless a USE_KOTLIN_SDK_* flag is on.
        sdkWalletBinder.bindInBackground(WalletUnlock.EncryptionKey(encryptionKey))

        // Phase 3e (docs/kotlin-sdk-migration-plan.md): profile write via
        // the Kotlin SDK behind USE_KOTLIN_SDK_DASHPAY_WRITES (default off).
        // NotBroadcast → run the dashj path below unchanged; Broadcast →
        // fetch the committed document and update the database, do NOT run
        // dashj; Ambiguous → surface like a dashj broadcast failure, never
        // retry via dashj in the same call. A profile carrying an avatar
        // hash/fingerprint needs the RAW avatar bytes — the SDK recomputes both
        // digests Rust-side and takes no precomputed pair — so the caller
        // fetches them from the same avatar URL the digests were computed over;
        // without them such a profile still comes back NotBroadcast and takes
        // the dashj path, which carries the precomputed digest.
        val sdkResult = sdkDashPayWrites.createOrUpdateProfile(
            ownUserId = blockchainIdentity.uniqueIdString,
            displayName = displayName,
            publicMessage = publicMessage,
            avatarUrl = avatarUrl,
            avatarBytes = avatarBytes,
            hasAvatarDigest = dashPayProfile.avatarHash != null || dashPayProfile.avatarFingerprint != null,
            doCreate = dashPayProfile.createdAt == 0L
        )
        when (sdkResult) {
            is SdkWriteResult.Broadcast -> {
                log.info("profile broadcast via Kotlin SDK; reconciling from platform")
                // The SDK write waits for platform confirmation, so the new
                // revision is committed and a plain read returns it. Read through
                // the Kotlin SDK like every other profile read. An unknown answer and
                // "no profile" both mean the committed profile could not be read back.
                val committed = sdkProfileQueries.profileOfIdentityOrNull(blockchainIdentity.uniqueIdString)
                    ?.orElse(null)
                    ?: throw IllegalStateException(
                        "profile was broadcast via the Kotlin SDK but could not be retrieved from " +
                            "platform; local state will reconcile on the next profile sync"
                    )
                val updatedDashPayProfile = committed.toDashPayProfile(dashPayProfile.username)
                platformRepo.updateDashPayProfile(updatedDashPayProfile)
                return updatedDashPayProfile
            }
            is SdkWriteResult.Ambiguous -> {
                log.error(
                    "SDK profile broadcast outcome ambiguous (may be broadcast); surfacing error " +
                        "without dashj retry"
                )
                throw sdkResult.cause as? Exception ?: RuntimeException(sdkResult.cause)
            }
            is SdkWriteResult.NotBroadcast -> {
                // Fall through to the unchanged dashj path.
            }
        }

        // Legacy Profiles.create/replace sign with the identity's HIGH key through
        // WalletSignerCallback → AuthenticationKeyChain.findKeyFromPubKey, which only knows
        // ISSUED chain keys — backfill any missing ones (SDK-created identities restored
        // into dashj have none); no-op for legacy-created identities.
        platformRepo.ensureIdentityChainKeys(blockchainIdentity.identity, encryptionKey)

        //Create Contact Request
        val timer: AnalyticsTimer
        val createdProfile = if (dashPayProfile.createdAt == 0L) {
            timer = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_PROFILE_CREATE)
            blockchainIdentity.registerProfile(displayName,
                publicMessage,
                avatarUrl,
                dashPayProfile.avatarHash,
                dashPayProfile.avatarFingerprint,
                encryptionKey)
        } else {
            timer = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_PROFILE_UPDATE)
            blockchainIdentity.updateProfile(displayName,
                publicMessage,
                avatarUrl,
                dashPayProfile.avatarHash,
                dashPayProfile.avatarFingerprint,
                encryptionKey)
        }
        timer.logTiming()
        log.info("profile broadcast")

        // TODO: Verify that the Contact Request was seen on the network?

        log.info("updated profile: $createdProfile")
        val updatedDashPayProfile = DashPayProfile.fromDocument(createdProfile, dashPayProfile.username)
        platformRepo.updateDashPayProfile(updatedDashPayProfile) //update the database since the cr was accepted
        return updatedDashPayProfile
    }
}
