/*
 * Copyright 2020 Dash Core Group
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.schildbach.wallet.ui.dashpay.work

import android.content.Context
import android.provider.Settings
import androidx.hilt.work.HiltWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.api.client.googleapis.auth.oauth2.GoogleCredential
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAuthIOException
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.DpnsNames
import de.schildbach.wallet.ui.dashpay.EditProfileViewModel
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.utils.GoogleDriveService
import de.schildbach.wallet.ui.dashpay.utils.preferDisplayLabel
import de.schildbach.wallet.security.SecurityGuard
import de.schildbach.wallet.service.platform.PlatformBroadcastService
import de.schildbach.wallet.service.platform.ProfileNotSentException
import de.schildbach.wallet.service.work.BaseWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.bitcoinj.crypto.KeyCrypterException
import org.bouncycastle.crypto.params.KeyParameter
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.ui.avatar.ProfilePictureHelper
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.*
import androidx.core.net.toUri
import de.schildbach.wallet.service.platform.IdentityRepository
import java.math.BigInteger

@HiltWorker
class UpdateProfileWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted parameters: WorkerParameters,
    val analytics: AnalyticsService,
    private val identityRepository: IdentityRepository,
    val platformRepo: PlatformRepo,
    val platformBroadcastService: PlatformBroadcastService,
    val googleDriveService: GoogleDriveService,
    val dashPayConfig: DashPayConfig)
    : BaseWorker(context, parameters) {

    companion object {
        private val log = LoggerFactory.getLogger(UpdateProfileWorker::class.java)
        const val KEY_PASSWORD = "UpdateProfileRequestWorker.PASSWORD"
        const val KEY_DISPLAY_NAME = "UpdateProfileRequestWorker.DISPLAY_NAME"
        const val KEY_PUBLIC_MESSAGE = "UpdateProfileRequestWorker.PUBLIC_MESSAGE"
        const val KEY_AVATAR_URL = "UpdateProfileRequestWorker.AVATAR_URL"
        const val KEY_AVATAR_HASH = "UpdateProfileRequestWorker.AVATAR_HASH"
        const val KEY_AVATAR_FINGERPRINT = "UpdateProfileRequestWorker.AVATAR_FINGERPRINT"
        const val KEY_USER_ID = "UpdateProfileRequestWorker.KEY_USER_ID"
        const val KEY_CREATED_AT = "UpdateProfileRequestWorker.CREATED_AT"
        const val KEY_LOCAL_AVATAR_URL_TO_UPLOAD = "UpdateProfileRequestWorker.AVATAR_URL_TO_UPLOAD"
        const val KEY_UPLOAD_SERVICE = "UpdateProfileRequestWorker.UPLOAD_SERVICE"

        /** How often a profile that was not sent is written again within one run of the work. */
        const val MAX_NOT_SENT_RETRIES = 5

        /** The pause before a profile that was not sent is written again. */
        const val NOT_SENT_RETRY_DELAY_MS = 10_000L

        /**
         * Runs [attempt], and again after [delayMs] each time it reports that the profile was
         * not sent ([ProfileNotSentException]), [maxRetries] times at most; the last such
         * failure is thrown.
         *
         * Nothing was submitted by an attempt that ends that way, so writing again is safe, and
         * its usual causes pass on their own: the SDK wallet's bind and identity scan are
         * started by the attempt that was refused, and a picture that could not be downloaded
         * is fetched again. Nothing else would make the write again: the retry on the More
         * screen has no profile to send. Any other failure may have submitted the profile and
         * is thrown at once.
         *
         * The attempts stay inside one run of the work, so a picture the run uploaded is not
         * uploaded again, as it would be if the work itself were retried.
         */
        internal suspend fun <T> retryingWhileNotSent(
            maxRetries: Int = MAX_NOT_SENT_RETRIES,
            delayMs: Long = NOT_SENT_RETRY_DELAY_MS,
            attempt: suspend () -> T
        ): T {
            var retries = 0
            while (true) {
                try {
                    return attempt()
                } catch (e: ProfileNotSentException) {
                    if (retries >= maxRetries) throw e
                    retries++
                    log.info("profile not sent ({}); writing it again, retry {} of {}", e.reason, retries, maxRetries)
                    delay(delayMs)
                }
            }
        }
    }

    override suspend fun doWorkWithBaseProgress(): Result {
        val displayName = inputData.getString(KEY_DISPLAY_NAME) ?: ""
        val publicMessage = inputData.getString(KEY_PUBLIC_MESSAGE) ?: ""
        var avatarUrl = inputData.getString(KEY_AVATAR_URL) ?: ""
        val avatarFingerprint = inputData.getByteArray(KEY_AVATAR_FINGERPRINT)
        val avatarHash = inputData.getByteArray(KEY_AVATAR_HASH)
        if (!inputData.keyValueMap.containsKey(KEY_CREATED_AT))
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to UpdateProfileError.DOCUMENT.name))
        val createdAt = inputData.getLong(KEY_CREATED_AT, 0L)
        val blockchainIdentity = identityRepository.blockchainIdentity
            ?: return Result.failure(workDataOf(KEY_ERROR_MESSAGE to UpdateProfileError.DOCUMENT.name))

        val encryptionKey: KeyParameter
        try {
            val password = SecurityGuard.getInstance().retrievePassword()
            encryptionKey = WalletApplication.getInstance().wallet!!.keyCrypter!!.deriveKey(password)
        } catch (ex: KeyCrypterException) {
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to UpdateProfileError.DECRYPTION.name))
        } catch (ex: Exception) {
            when (ex) {
                is GeneralSecurityException,
                is IOException -> {
                    analytics.logError(ex, "Failed to create/update profile: retrieve password")
                    return Result.failure(workDataOf(KEY_ERROR_MESSAGE to UpdateProfileError.PASSWORD.name))
                }
                else -> throw ex
            }
        }

        // Perform the image upload here
        val avatarUrlToUpload = inputData.getString(KEY_LOCAL_AVATAR_URL_TO_UPLOAD)?:""
        val uploadService = inputData.getString(KEY_UPLOAD_SERVICE)?:""
        // The RAW avatar image — the Kotlin-SDK profile write recomputes the
        // avatarHash + perceptual fingerprint Rust-side from these bytes
        // instead of taking the precomputed pair below, so without them a
        // picture is not written (see broadcastUpdatedProfile). When we just
        // uploaded the picture to Drive the local file IS those bytes (no round
        // trip needed); otherwise they are fetched from the avatar URL further down.
        var avatarBytes: ByteArray? = null
        if (avatarUrlToUpload.isNotEmpty()) {
            val avatarFile = File(avatarUrlToUpload)
            @Suppress("BlockingMethodInNonBlockingContext")
            when (uploadService) {
                EditProfileViewModel.ProfilePictureStorageService.GOOGLE_DRIVE.name -> {
                    val avatarFileBytes = avatarFile.readBytes()
                    avatarBytes = avatarFileBytes
                    val fileId = saveToGoogleDrive(applicationContext, avatarFileBytes)
                    avatarUrl = "https://drive.google.com/uc?export=view&id=$fileId"
                }
                EditProfileViewModel.ProfilePictureStorageService.IMGUR.name -> {
                    //TODO:
                }
            }
        }

        // Recalculate avatarHash if missing but avatarUrl exists
        val (finalAvatarHash, finalFingerprint) = if (avatarHash == null && avatarUrl.isNotEmpty()) {
            try {
                val uri = avatarUrl.toUri()
                var computedHash: ByteArray? = null
                var computedFingerprint: BigInteger? = null
                val countDownLatch = java.util.concurrent.CountDownLatch(1)
                
                org.dash.wallet.common.ui.avatar.ProfilePictureHelper.avatarHashAndFingerprint(
                    applicationContext, uri, null,
                    object : org.dash.wallet.common.ui.avatar.ProfilePictureHelper.OnResourceReadyListener {
                        override fun onResourceReady(avatarHash: org.dash.wallet.common.data.TxId?, avatarFingerprint: BigInteger?) {
                            computedHash = avatarHash?.bytes
                            computedFingerprint = avatarFingerprint
                            countDownLatch.countDown()
                        }
                    }
                )
                
                // Wait for hash computation (with timeout)
                if (countDownLatch.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    Pair(computedHash, computedFingerprint?.toByteArray())
                } else {
                    log.warn("Timeout waiting for avatar hash computation")
                    Pair(null, null)
                }
            } catch (ex: Exception) {
                log.error("Failed to compute avatar hash", ex)
                Pair(null, null)
            }
        } else {
            Pair(avatarHash, avatarFingerprint)
        }

        // getUniqueUsername() is the first key of the wrapper's usernameStatuses
        // map, which recoverUsernames() keys on the DPNS NORMALIZED label —
        // persisting it here replaced the profile's DISPLAY username with the
        // folded form ("br1an-s21") on every profile edit, until the next
        // contact-profile sync rewrote it from the domain document's `.label`.
        // The username is local-only (broadcastUpdatedProfile carries just
        // displayName/publicMessage/avatar on chain), so prefer the human label
        // the existing profile row already holds for the same DPNS name.
        val recoveredUsername = blockchainIdentity.getUniqueUsername()
        val dashPayProfile = DashPayProfile(blockchainIdentity.uniqueIdString,
                preferDisplayLabel(
                    identityRepository.getLocalUserProfile()?.username,
                    recoveredUsername,
                    DpnsNames::normalizeLabel
                ),
                displayName,
                publicMessage,
                avatarUrl,
                finalAvatarHash,
                finalFingerprint,
                createdAt
        )

        return try {
            val profileRequestResult = retryingWhileNotSent {
                // Nothing was uploaded from a local file, so pull the raw image from the
                // avatar URL itself, the file the SDK's Rust-side digests are computed
                // over. A failure leaves avatarBytes null: broadcastUpdatedProfile then
                // writes the profile only if it is an update that keeps the published
                // picture, and reports it as not sent otherwise. Every attempt that still
                // has no image fetches it again.
                if (avatarBytes == null && avatarUrl.isNotEmpty()) {
                    avatarBytes = withContext(Dispatchers.IO) {
                        ProfilePictureHelper.avatarBytesBlocking(applicationContext, avatarUrl.toUri())
                    }
                }
                platformBroadcastService.broadcastUpdatedProfile(dashPayProfile, encryptionKey, avatarBytes)
            }
            Result.success(workDataOf(
                    KEY_USER_ID to profileRequestResult.userId
            ))
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            analytics.logError(ex, "Failed to create/update profile: broadcast state transition")
            formatExceptionMessage("create/update profile", ex)
            Result.failure(workDataOf(
                    KEY_ERROR_MESSAGE to UpdateProfileError.BROADCAST.name))
        }
    }

    private suspend fun saveToGoogleDrive(context: Context, encryptedBackup: ByteArray): String? {
        return try {
            log.error("saving to google drive from the worker")

            val uploadedAvatarFilename = UUID.randomUUID().toString()
            val secureId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            val accessToken = dashPayConfig.getGoogleDriveAccessToken()

            if (accessToken.isNullOrEmpty()) {
                log.error("No Google Drive access token available")
                return null
            }
            
            // Create a credential using the stored access token
            val credential = GoogleCredential().setAccessToken(accessToken)
            
            return googleDriveService.uploadImage(credential, uploadedAvatarFilename, encryptedBackup, secureId)
        } catch (t: Throwable) {
            analytics.logError(t, "Failed to upload to Google Drive")
            if (t is GoogleAuthIOException) {
                // Handle authentication errors
                log.error("Google authentication failed", t)
            }
            null
        }
    }
}