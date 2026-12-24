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
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.SdkMasternodeQueries
import de.schildbach.wallet.service.platform.sdk.SdkProfileMapping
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
     * The whole write — the create-or-update decision, the SDK write and the local reconcile —
     * runs under [DashPayProfileWriteLock], so the automatic shielded address publish (MO-1243)
     * never interleaves its read-modify-write with it.
     *
     * Kotlin SDK only, with no dashj-platform call: the SDK write merges onto the document on
     * Platform and keeps the fields Edit Profile does not edit (the shielded, core and platform
     * payment addresses), which a dashj write would not carry. A write the SDK did not submit
     * ([SdkWriteResult.NotBroadcast]) fails the save; there is no fallback.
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
        val localProfile = identityRepository.getLocalUserProfile()
        val createdAtKnown = dashPayProfile.createdAt != 0L || (localProfile?.createdAt ?: 0L) != 0L
        var remoteProfile: OwnProfileRead? = null
        val isCreate = if (createdAtKnown) {
            false
        } else {
            remoteProfile = try {
                sdkProfileQueries.currentOwnProfile(blockchainIdentity.uniqueIdString)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.warn("could not read the profile from Platform; the profile save fails", e)
                throw e
            }
            remoteProfile?.let { remote ->
                // The local row missed a profile created elsewhere: take Platform's now, so it
                // has the createdAt even if the write below fails. Best-effort; the write
                // reconciles too.
                try {
                    platformRepo.updateDashPayProfile(
                        DashPayProfile.fromDocument(remote.document, dashPayProfile.username)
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
        val ownId = blockchainIdentity.uniqueIdString

        // The SDK computes avatarHash / avatarFingerprint only from the raw avatar bytes. An
        // update whose avatarUrl is unchanged may go without them (the stored hashes stay); a
        // changed one without them the SDK refuses before signing, with an untyped error that
        // reads as "may have been submitted". So refuse that case here, where it is provably
        // nothing submitted. The caller downloads the bytes of a changed avatar, so this is
        // only a download that failed.
        if (!isCreate && avatarUrl != null && avatarBytes == null) {
            val currentAvatarUrl = when {
                remoteProfile != null -> remoteProfile.avatarUrl
                localProfile != null -> localProfile.avatarUrl.takeIf { it.isNotEmpty() }
                else -> try {
                    sdkProfileQueries.currentOwnProfile(ownId)?.avatarUrl
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    log.warn("could not read the profile from Platform; the profile save fails", e)
                    throw e
                }
            }
            if (currentAvatarUrl != avatarUrl) {
                throw ProfileNotSubmittedException(
                    "the avatar changed but its image could not be read, so its hashes cannot be computed"
                )
            }
        }

        // The (re)bind while the decrypt key is in scope — see sendContactRequest — and,
        // unlike there, waited for: the profile write has no fallback, and its preflight needs
        // the wallet bound. The bind runs on the binder's own scope, so a bind that fails or is
        // inert (flags off) completes the job without throwing here; the write's preflight then
        // fails with its reason. Only this caller's own cancellation is thrown.
        sdkWalletBinder.bindInBackground(WalletUnlock.EncryptionKey(encryptionKey)).join()

        // The profile write, through the Kotlin SDK only. Broadcast → read the committed
        // document back and update the database; Ambiguous → surface the error (it may have
        // been written; never retried here); NotBroadcast → nothing was submitted: the save
        // fails with the reason.
        val timer = AnalyticsTimer(
            analytics,
            log,
            if (isCreate) {
                AnalyticsConstants.Process.PROCESS_PROFILE_CREATE
            } else {
                AnalyticsConstants.Process.PROCESS_PROFILE_UPDATE
            }
        )
        val sdkResult = sdkDashPayWrites.createOrUpdateProfile(
            ownUserId = ownId,
            displayName = displayName,
            publicMessage = publicMessage,
            avatarUrl = avatarUrl,
            avatarBytes = avatarBytes,
            doCreate = isCreate
        )
        when (sdkResult) {
            is SdkWriteResult.Broadcast -> {
                timer.logTiming()
                log.info("profile broadcast via Kotlin SDK; reconciling from platform")
                return reconcileAfterWrite(ownId, dashPayProfile, localProfile, sdkResult.value)
            }
            is SdkWriteResult.Ambiguous -> {
                log.error("SDK profile broadcast outcome ambiguous (may be broadcast); surfacing the error")
                throw sdkResult.cause as? Exception ?: RuntimeException(sdkResult.cause)
            }
            is SdkWriteResult.NotBroadcast -> {
                log.warn("SDK profile write not submitted: {}", sdkResult.reason, sdkResult.cause)
                throw ProfileNotSubmittedException(sdkResult.reason, sdkResult.cause)
            }
        }
    }

    /**
     * The local row after a confirmed SDK profile write. The SDK waits for Platform, so the
     * write landed: nothing here fails the save.
     * - The profile read back from Platform, when that read works.
     * - Otherwise the merged profile the write returned ([writtenJson], see
     *   [SdkProfileMapping.writtenProfileFromJson]): what Platform now holds, including a field
     *   this save sent as null, which the SDK kept. createdAt from the local row, else the
     *   caller's (one that stays 0 after a create makes the next save ask Platform); updatedAt
     *   now.
     * - Neither: the local row is not written (the next profile sync corrects it) and is
     *   returned as it is, or the caller's profile when there is none.
     */
    private suspend fun reconcileAfterWrite(
        ownId: String,
        written: DashPayProfile,
        localProfile: DashPayProfile?,
        writtenJson: String?
    ): DashPayProfile {
        val readBack = try {
            sdkProfileQueries.currentOwnProfile(ownId)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log.warn("profile written, but reading it back from Platform failed", e)
            null
        }
        val updated = if (readBack != null) {
            DashPayProfile.fromDocument(readBack.document, written.username)
        } else {
            val merged = SdkProfileMapping.writtenProfileFromJson(writtenJson)
            if (merged == null) {
                log.warn(
                    "profile written, but neither the read-back nor the write's result says what " +
                        "it holds; the local row waits for the next profile sync"
                )
                return localProfile ?: written
            }
            log.info("profile written; the local row takes the merged profile the write returned")
            DashPayProfile(
                userId = ownId,
                username = written.username,
                displayName = merged.displayName.orEmpty(),
                publicMessage = merged.publicMessage.orEmpty(),
                avatarUrl = merged.avatarUrl.orEmpty(),
                avatarHash = merged.avatarHash,
                avatarFingerprint = merged.avatarFingerprint,
                createdAt = localProfile?.createdAt?.takeIf { it != 0L } ?: written.createdAt,
                updatedAt = System.currentTimeMillis()
            )
        }
        try {
            platformRepo.updateDashPayProfile(updated)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            log.warn("profile written, but the local row could not be updated", e)
        }
        return updated
    }
}

/**
 * A profile save that submitted nothing: the Kotlin SDK refused the write before broadcasting
 * it ([SdkWriteResult.NotBroadcast]), or Edit Profile refused it first. Safe to try again.
 */
class ProfileNotSubmittedException(reason: String, cause: Throwable? = null) :
    IllegalStateException("profile not saved, nothing was submitted: $reason", cause)
