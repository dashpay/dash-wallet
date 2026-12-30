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
import de.schildbach.wallet.service.platform.sdk.PlatformContactRequest
import de.schildbach.wallet.service.platform.sdk.PlatformProfile
import de.schildbach.wallet.service.platform.sdk.PublishedVerificationLink
import de.schildbach.wallet.service.platform.sdk.SdkContactRequestQueries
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
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.KeyId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.crypto.params.KeyParameter
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.services.analytics.AnalyticsTimer
import org.dashj.platform.dashpay.callback.WalletSignerCallback
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.Optional
import javax.inject.Inject

interface PlatformBroadcastService {
    /**
     * [avatarBytes] is the RAW avatar image, when the caller has it. Only the
     * Kotlin-SDK profile write uses it (it recomputes the avatarHash +
     * fingerprint Rust-side); the dashj path keeps using the precomputed
     * digest carried by [dashPayProfile]. Null keeps an avatar-bearing profile
     * on dashj.
     */
    /**
     * Creates the DashPay profile of the wallet's identity or updates it, through the Kotlin SDK
     * only. One attempt. A [dashPayProfile] with a `createdAt` is an update. One without is a
     * profile the wallet has not seen: Platform is asked whether the identity has one, and it is
     * created only when Platform says there is none.
     *
     * A text that is empty is not written: a new profile leaves it out, and an update leaves it
     * as published. [avatarBytes] is the image at the profile's `avatarUrl`; the SDK computes
     * both avatar digests from it. Without it a picture is not written: the update of a profile
     * that already publishes that picture goes ahead and leaves it as it is, and any other
     * write is not made.
     *
     * Returns the profile once it is on Platform: the stored row, or [dashPayProfile] itself
     * (not stored) when the written profile could not be read back and the contact sync is left
     * to store it. Throws [ProfileNotSentException] when nothing was submitted (writing again
     * is safe), and the SDK's error when the profile may have been submitted.
     * [encryptionKey] only lets the wallet (re)bind to the SDK in the background.
     */
    suspend fun broadcastUpdatedProfile(
        dashPayProfile: DashPayProfile,
        encryptionKey: KeyParameter,
        avatarBytes: ByteArray? = null
    ): DashPayProfile
    suspend fun sendContactRequest(toUserId: String): DashPayContactRequest

    /**
     * Sends a contact request to identity [toUserId], through the Kotlin SDK only. One attempt.
     *
     * Returns the request once it is on Platform: the stored row, or a provisional one (ids
     * only, not stored) when the request could not be read back and the contact sync is left to
     * store it. Throws [ContactRequestNotSentException] when nothing was submitted (sending
     * again is safe), and the SDK's error when the request may have been submitted.
     * [encryptionKey] only lets the wallet (re)bind to the SDK in the background.
     */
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

/**
 * A contact request that was not submitted: [reason] says why. Nothing is on Platform, so sending
 * it again is safe.
 */
class ContactRequestNotSentException(val reason: String, cause: Throwable? = null) :
    Exception("contact request not sent: $reason", cause)

/**
 * A profile that was not written: [reason] says why. Nothing is on Platform, so writing it again
 * is safe.
 */
class ProfileNotSentException(val reason: String, cause: Throwable? = null) :
    Exception("profile not sent: $reason", cause)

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
    val sdkProfileQueries: SdkProfileQueries,
    val sdkContactRequestQueries: SdkContactRequestQueries
) : PlatformBroadcastService {
    companion object {
        private val log: Logger = LoggerFactory.getLogger(PlatformDocumentBroadcastService::class.java)

        /**
         * Hard cap on the bookkeeping after a send: the read-back, the row
         * and the contact's profile together. The send has already succeeded
         * when this runs, so the only thing at stake is whether the
         * bookkeeping happens now or on the next contact sync — never worth
         * minutes of spinner. Propagation normally resolves in the first
         * attempt or two (~1-3 s).
         */
        const val SDK_SEND_RECONCILE_CAP_MS = 30_000L

        /** How often the sent request is read back before the contact sync is left to find it. */
        const val SENT_REQUEST_READ_ATTEMPTS = 10

        /** The pause between two read-backs of the sent request. */
        const val SENT_REQUEST_READ_DELAY_MS = 1_000L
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
        // An identity that is not loaded, or is loaded without its id yet, has sent nothing.
        val ownUserId = identityRepository.blockchainIdentity?.uniqueIdStringOrNull()
            ?: throw ContactRequestNotSentException("the identity is not loaded")

        // Opportunistic background (re)bind: this call site holds the wallet decrypt key, so a
        // bind that failed (or never ran) at platform-sync start is healed here and the NEXT
        // request can be sent. Fire-and-forget, and whatever the Kotlin-SDK flags say: this
        // write has no other client, so with every flag off nothing else would bind the wallet.
        sdkWalletBinder.bindForSdkOnlyWriteInBackground(WalletUnlock.EncryptionKey(encryptionKey))

        // The Kotlin SDK is the only writer. This also covers ACCEPTING an incoming request: in
        // this app "accept" is this reciprocal send (every accept action funnels here through
        // SendContactRequestWorker), and the bookkeeping for the incoming half is done by
        // PlatformSyncService when that request is synced.
        when (val sdkResult = sdkDashPayWrites.sendContactRequest(ownUserId, toUserId)) {
            is SdkWriteResult.NotBroadcast -> {
                log.warn("contact request not sent: {}", sdkResult.reason)
                // One cause is an SDK wallet that does not manage the identity after its
                // discovery retry gave up. Nothing else here would look for the identity again,
                // so ask for one more scan; the binder ignores the request in every other case.
                sdkWalletBinder.rearmIdentityDiscovery()
                // There is no second client to run: the caller learns that nothing was sent.
                throw ContactRequestNotSentException(sdkResult.reason, sdkResult.cause)
            }
            is SdkWriteResult.Ambiguous -> {
                log.error("SDK contact request outcome ambiguous (may be broadcast); surfacing the error")
                throw sdkResult.cause as? Exception ?: RuntimeException(sdkResult.cause)
            }
            is SdkWriteResult.Broadcast -> log.info("contact request sent via Kotlin SDK; reading it back")
        }

        // The SDK confirmed the broadcast, so the request is on Platform and NOTHING below may
        // fail or stall the operation: a caller told of a failure here would send again a
        // request that exists. The bookkeeping is capped as a whole and contained, and whatever
        // it could not do is left to the contact sync.
        var stored: DashPayContactRequest? = null
        try {
            withTimeoutOrNull(SDK_SEND_RECONCILE_CAP_MS) {
                val row = readBackSentContactRequest(ownUserId, toUserId)?.toDashPayContactRequest()
                    ?: return@withTimeoutOrNull
                identityRepository.updateDashPayContactRequest(row)
                stored = row
                platformRepo.updateDashPayProfile(toUserId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("recording the sent contact request failed; deferring to contact sync (non-fatal)", e)
        }
        if (stored == null) {
            log.warn(
                "contact request is on Platform but was not stored within {} ms; deferring to contact sync",
                SDK_SEND_RECONCILE_CAP_MS
            )
        }
        // The contact sync does the rest, and all of it when the request was not stored: the
        // wallet's receiving key chain for this contact (its key-chain repair adds it for a
        // stored sent request that has none), a profile that is missing and, for a request that
        // is not stored yet, the row. Asked for before the listeners, which are not the wallet's
        // code and must not stand between a sent request and its key chain.
        platformSyncService.requestContactUpdate()
        if (stored != null) {
            try {
                platformSyncService.fireContactsUpdatedListeners()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("a contacts listener failed after a sent contact request (non-fatal)", e)
            }
        }
        // A request that was not stored is reported with a provisional row, for the caller's
        // success payload (userId/toUserId) only. It is NOT stored: the stored row must come
        // from the real document, which carries the key indices and the account reference.
        return stored ?: DashPayContactRequest(
            userId = ownUserId,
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

    /**
     * The request [ownUserId] just sent to [toUserId], read through the Kotlin SDK. A node may
     * answer before it has the request, and an answer may be unknown, so the read is repeated up
     * to [SENT_REQUEST_READ_ATTEMPTS] times, [SENT_REQUEST_READ_DELAY_MS] apart. Null when no
     * attempt returned it.
     */
    private suspend fun readBackSentContactRequest(ownUserId: String, toUserId: String): PlatformContactRequest? {
        repeat(SENT_REQUEST_READ_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SENT_REQUEST_READ_DELAY_MS)
            sdkContactRequestQueries.sentContactRequestOrNull(ownUserId, toUserId)?.orElse(null)?.let { return it }
        }
        return null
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
        // An identity that is not loaded, or is loaded without its id yet, has written nothing.
        val ownUserId = identityRepository.blockchainIdentity?.uniqueIdStringOrNull()
            ?: throw ProfileNotSentException("the identity is not loaded")

        val displayName = dashPayProfile.displayName.ifEmpty { null }
        val publicMessage = dashPayProfile.publicMessage.ifEmpty { null }

        // Opportunistic background (re)bind while the decrypt key is in scope, see
        // sendContactRequest. Whatever the Kotlin-SDK flags say: this write has no other client.
        sdkWalletBinder.bindForSdkOnlyWriteInBackground(WalletUnlock.EncryptionKey(encryptionKey))

        // What Platform publishes for this identity. Read once at most, and only when the write
        // depends on it. Null is unknown, not "no profile".
        var publishedWasRead = false
        var publishedProfile: Optional<PlatformProfile>? = null
        val published: suspend () -> Optional<PlatformProfile>? = {
            if (!publishedWasRead) {
                publishedProfile = sdkProfileQueries.profileOfIdentityOrNull(ownUserId)
                publishedWasRead = true
            }
            publishedProfile
        }

        // A row with no creation time is one the wallet has not seen a profile for. That is not
        // "none is published": the profile may have been created a moment ago and not read
        // back, or on another device. Creating it again would be refused, so Platform is asked.
        val doCreate = dashPayProfile.createdAt == 0L && run {
            val known = published() ?: throw ProfileNotSentException(
                "the wallet has not seen a profile for the identity, and the published profile could not be read"
            )
            !known.isPresent
        }

        val picture = pictureToWrite(dashPayProfile.avatarUrl.ifEmpty { null }, avatarBytes, doCreate, published)

        // The Kotlin SDK is the only writer.
        val timer = AnalyticsTimer(
            analytics,
            log,
            if (doCreate) {
                AnalyticsConstants.Process.PROCESS_PROFILE_CREATE
            } else {
                AnalyticsConstants.Process.PROCESS_PROFILE_UPDATE
            }
        )
        val sdkResult = sdkDashPayWrites.createOrUpdateProfile(
            ownUserId = ownUserId,
            displayName = displayName,
            publicMessage = publicMessage,
            avatarUrl = picture?.url,
            avatarBytes = picture?.bytes,
            doCreate = doCreate
        )
        when (sdkResult) {
            is SdkWriteResult.NotBroadcast -> {
                log.warn("profile not sent: {}", sdkResult.reason)
                // As for a contact request: one cause is an SDK wallet that does not manage the
                // identity after its discovery retry gave up, so ask for one more scan.
                sdkWalletBinder.rearmIdentityDiscovery()
                // There is no second client to run: the caller learns that nothing was written.
                throw ProfileNotSentException(sdkResult.reason, sdkResult.cause)
            }
            is SdkWriteResult.Ambiguous -> {
                log.error("SDK profile broadcast outcome ambiguous (may be broadcast); surfacing the error")
                throw sdkResult.cause as? Exception ?: RuntimeException(sdkResult.cause)
            }
            is SdkWriteResult.Broadcast -> {
                timer.logTiming()
                log.info("profile broadcast via Kotlin SDK; reading it back")
            }
        }

        // The SDK confirmed the broadcast, so the profile is on Platform and NOTHING below may
        // fail or stall the operation: a caller told of a failure here would write again a
        // profile that is written. The read-back is capped and contained, and a profile it
        // could not store is left to the contact sync, which reads the own profile too.
        var stored: DashPayProfile? = null
        try {
            withTimeoutOrNull(SDK_SEND_RECONCILE_CAP_MS) {
                // An unknown answer and "no profile" both mean the committed profile could not
                // be read back.
                val committed = sdkProfileQueries.profileOfIdentityOrNull(ownUserId)?.orElse(null)
                    ?: return@withTimeoutOrNull
                val row = committed.toDashPayProfile(dashPayProfile.username)
                platformRepo.updateDashPayProfile(row)
                stored = row
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("the profile was written, but storing it failed; the contact sync will store it", e)
        }
        stored?.let { return it }

        log.warn("the profile was written but could not be read back; the contact sync will store it")
        try {
            platformSyncService.requestContactUpdate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("requesting a contact sync after the profile write failed", e)
        }
        // Provisional: the profile as it was asked for. It is not stored here; the caller's
        // success payload needs only the owner.
        return dashPayProfile
    }

    /** The picture a profile write names: its URL, and the image the SDK computes both digests from. */
    private class ProfilePicture(val url: String, val bytes: ByteArray)

    /**
     * The picture the write of a profile names, or null for none: the SDK then publishes no
     * picture with a new profile and leaves the published one as it is in an update.
     *
     * A picture goes out only with its image ([avatarBytes]): the SDK computes both digests from
     * it, and Platform accepts no picture URL without them. When [avatarUrl] is set and the
     * image could not be fetched, the write still goes ahead, naming no picture, if it updates
     * a profile whose published picture is the same URL: nothing about the picture is being
     * changed then. In every other such case, a new profile, a different or no published
     * picture, or a published profile that could not be read, nothing is written and
     * [ProfileNotSentException] is thrown. [published] is what Platform publishes for the
     * identity, null when that is unknown.
     */
    private suspend fun pictureToWrite(
        avatarUrl: String?,
        avatarBytes: ByteArray?,
        doCreate: Boolean,
        published: suspend () -> Optional<PlatformProfile>?
    ): ProfilePicture? {
        if (avatarUrl == null) return null
        if (avatarBytes != null) return ProfilePicture(avatarUrl, avatarBytes)
        if (doCreate) throw ProfileNotSentException("the picture could not be downloaded")

        // Null is unknown, not "no profile": the published picture is not known to be this one.
        val publishedProfile = published()
            ?: throw ProfileNotSentException(
                "the picture could not be downloaded, and the published profile could not be read"
            )
        if (publishedProfile.orElse(null)?.avatarUrl != avatarUrl) {
            throw ProfileNotSentException("the picture could not be downloaded")
        }
        log.info("the picture could not be downloaded; it is the published one, so the update leaves it as it is")
        return null
    }
}
