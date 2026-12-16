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
import de.schildbach.wallet.service.platform.sdk.SdkDashPayWrites
import de.schildbach.wallet.service.platform.sdk.SdkIdentityVerifyWrites
import de.schildbach.wallet.service.platform.sdk.SdkMasternodeQueries
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkWalletBinder
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.WalletUnlock
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import org.bitcoinj.core.Context
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.KeyId
import org.bitcoinj.core.Sha256Hash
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
import org.dashj.platform.dashpay.callback.SimpleSignerCallback
import org.dashj.platform.dashpay.callback.WalletSignerCallback
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.dpp.voting.ResourceVoteChoice
import org.dashj.platform.dpp.voting.Vote
import org.dashj.platform.sdk.Purpose
import org.dashj.platform.wallet.IdentityVerifyDocument
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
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
    suspend fun broadcastIdentityVerify(username: String, url: String, encryptionKey: KeyParameter?): IdentityVerifyDocument
    suspend fun broadcastUsernameVotes(
        usernames: List<String>,
        resourceVoteChoices: List<ResourceVoteChoice>,
        masternodeKeys: List<ByteArray>,
        encryptionKey: KeyParameter?
    ): List<Triple<ResourceVoteChoice, Vote?, Exception?>>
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
    val profileWriteLock: DashPayProfileWriteLock,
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

    override suspend fun broadcastIdentityVerify(username: String, url: String, encryptionKey: KeyParameter?): IdentityVerifyDocument {
        val blockchainIdentity = identityRepository.blockchainIdentity
            ?: throw IllegalStateException("blockchain identity not available; ensure identity is loaded before calling PlatformBroadcastService.broadcastIdentityVerify")

        // Opportunistic background (re)bind, mirroring sendContactRequest:
        // this call site holds the wallet decrypt key, so a bind that failed
        // (or never ran) at platform-sync start is healed here and the NEXT
        // write can take the SDK path. Fire-and-forget; inert unless a
        // USE_KOTLIN_SDK_* flag is on.
        encryptionKey?.let { sdkWalletBinder.bindInBackground(WalletUnlock.EncryptionKey(it)) }

        // dashpay/platform#4088 (light way): the identityVerify document is
        // routed through the Kotlin SDK's GENERIC document-create API behind
        // USE_KOTLIN_SDK_DASHPAY_WRITES (default off) — same trust domain as
        // the other Platform document writes, no dedicated SDK surface. The
        // result is three-valued to keep the no-double-broadcast invariant:
        // NotBroadcast → the SDK definitively submitted nothing, run the
        // dashj path below unchanged; Broadcast → the document is on
        // Platform, return the rebuilt document (all fields are
        // client-determined) and do NOT run dashj; Ambiguous → surface the
        // failure exactly like a dashj broadcast failure — never retry via
        // dashj in the same call.
        when (
            val sdkResult = sdkIdentityVerifyWrites.createForDashDomain(
                blockchainIdentity.uniqueIdString,
                username,
                url
            )
        ) {
            is SdkWriteResult.Broadcast -> {
                log.info("identity verify document sent via Kotlin SDK")
                return sdkResult.value
            }
            is SdkWriteResult.Ambiguous -> {
                log.error(
                    "SDK identity verify outcome ambiguous (may be broadcast); surfacing error " +
                        "without dashj retry"
                )
                throw sdkResult.cause as? Exception ?: RuntimeException(sdkResult.cause)
            }
            is SdkWriteResult.NotBroadcast -> {
                // Fall through to the unchanged dashj path.
            }
        }

        // Same WalletSignerCallback → findKeyFromPubKey resolution as the contact request
        // path: backfill identity chain keys that were never issued (SDK-created identities
        // restored into dashj); no-op otherwise.
        platformRepo.ensureIdentityChainKeys(blockchainIdentity.identity, encryptionKey)

        // Create Identity Verify
        val timer = AnalyticsTimer(analytics, log, AnalyticsConstants.Process.PROCESS_CONTACT_REQUEST_SEND)
        val identityVerifyDocument = platform.identityVerify.createForDashDomain(
            username,
            url,
            blockchainIdentity.identity!!,
            WalletSignerCallback(walletDataProvider.wallet!!, encryptionKey)
        )
        timer.logTiming()
        log.info("identity verify sent")

        log.info("contact request: $identityVerifyDocument")

        return identityVerifyDocument
    }

    override suspend fun broadcastUsernameVotes(
        usernames: List<String>,
        resourceVoteChoices: List<ResourceVoteChoice>,
        masternodeKeys: List<ByteArray>,
        encryptionKey: KeyParameter?
    ): List<Triple<ResourceVoteChoice, Vote?, Exception?>> {
        Preconditions.checkArgument(usernames.size == resourceVoteChoices.size)
        val votes = arrayListOf<Triple<ResourceVoteChoice, Vote?, Exception?>>()
        masternodeKeys.forEach { masternodeKeyBytes ->
            // determine identity
            val masternodeKey = ECKey.fromPrivate(masternodeKeyBytes)
            val votingKeyId = KeyId.fromBytes(masternodeKey.pubKeyHash)
            val boas = ByteArrayOutputStream(32 + 20)
            // dashj first (pre-cutover behavior unchanged); once dashj sync is
            // held its masternode list is empty, so fall back to the SDK's DML
            // lookup. Only the proTxHash discovery is routed — the vote
            // broadcast below stays on dashj-platform DAPI.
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
                try {
                    boas.write(proTxHash.bytes)
                    boas.write(masternodeKey.pubKeyHash)
                    val idBytes = Sha256Hash.of(boas.toByteArray())
                    val identity = platform.identities.get(Identifier.from(idBytes.bytes))
                    val votingIdentityPublicKey = identity!!.publicKeys.first { it.purpose == Purpose.VOTING }

                    usernames.forEachIndexed { index, username ->
                        val resourceVoteChoice = resourceVoteChoices[index]
                        try {
                            val vote = platform.names.broadcastVote(
                                resourceVoteChoice,
                                username,
                                proTxHash,
                                votingIdentityPublicKey,
                                SimpleSignerCallback(
                                    mapOf(votingIdentityPublicKey to masternodeKey),
                                    encryptionKey
                                )
                            )
                            votes.add(Triple(resourceVoteChoice, vote, null))
                        } catch (e: Exception) {
                            votes.add(Triple(resourceVoteChoice, null, e))
                        }
                    }
                } catch (e: Exception) {
                    log.info("broadcast username vote failed:", e)
                }
            }
        }
        return votes
    }

    /**
     * The whole write — the create-or-update decision, the SDK attempt, the dashj fallback and
     * the local reconcile — runs under [DashPayProfileWriteLock], so the automatic shielded
     * address publish (MO-1243) never interleaves its read-modify-write with it.
     *
     * Create or update: a profile document is never deleted, so a known createdAt (the
     * caller's, or the local row's) proves it exists and the save updates, with no Platform
     * read. Only when neither knows one does one read of the profile from Platform
     * ([SdkProfileQueries.currentOwnProfile]) decide: the shielded address publish may have
     * created the document without the local row learning of it (a failed read-back, a process
     * death). A read that fails fails the save; nothing is written.
     */
    @Throws(Exception::class)
    override suspend fun broadcastUpdatedProfile(
        dashPayProfile: DashPayProfile,
        encryptionKey: KeyParameter,
        avatarBytes: ByteArray?
    ): DashPayProfile = profileWriteLock.withLock {
        broadcastUpdatedProfileLocked(dashPayProfile, encryptionKey, avatarBytes)
    }

    private suspend fun broadcastUpdatedProfileLocked(
        dashPayProfile: DashPayProfile,
        encryptionKey: KeyParameter,
        avatarBytes: ByteArray?
    ): DashPayProfile {
        log.info("broadcast profile")
        val blockchainIdentity = identityRepository.blockchainIdentity
            ?: throw IllegalStateException("blockchain identity not available; ensure identity is loaded before calling PlatformBroadcastService.broadcastUpdatedProfile")

        // A profile document is never deleted: a known createdAt (the caller's or the local
        // row's) proves it exists, so update without asking Platform. With neither, the shielded
        // address publish may still have created the document and not reconciled the local row
        // (its read-back failed, the process died), and creating again fails on Platform, so
        // Platform decides. That read throws on failure: unknown is not "none".
        val createdAtKnown = dashPayProfile.createdAt != 0L ||
            (identityRepository.getLocalUserProfile()?.createdAt ?: 0L) != 0L
        val isCreate = if (createdAtKnown) {
            false
        } else {
            val remoteProfile = try {
                sdkProfileQueries.currentOwnProfile(blockchainIdentity.uniqueIdString)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.warn("could not read the profile from Platform; the profile save fails", e)
                throw e
            }
            if (remoteProfile != null) {
                // The local row missed a profile created elsewhere: take Platform's now, so it
                // has the createdAt even if the write below fails. Best-effort; the write
                // reconciles too.
                try {
                    platformRepo.updateDashPayProfile(
                        DashPayProfile.fromDocument(remoteProfile.document, dashPayProfile.username)
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log.warn("could not reconcile the local profile row from Platform", e)
                }
            }
            remoteProfile == null
        }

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
            doCreate = isCreate
        )
        when (sdkResult) {
            is SdkWriteResult.Broadcast -> {
                log.info("profile broadcast via Kotlin SDK; reconciling from platform")
                // The SDK write waits for platform confirmation, so the new
                // revision is committed and a plain read returns it.
                val document = platform.profiles.get(blockchainIdentity.uniqueIdString)
                    ?: throw IllegalStateException(
                        "profile was broadcast via the Kotlin SDK but could not be retrieved from " +
                            "platform; local state will reconcile on the next profile sync"
                    )
                val updatedDashPayProfile = DashPayProfile.fromDocument(document, dashPayProfile.username)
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
        val createdProfile = if (isCreate) {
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
