package de.schildbach.wallet.ui.dashpay.utils

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import de.schildbach.wallet.data.ImgurUploadResponse
import de.schildbach.wallet_test.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.util.CredentialRedactor
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject

class ImgurService @Inject constructor(
    private val analytics: AnalyticsService,
    private val config: Configuration
) {
    private val log = LoggerFactory.getLogger(ImgurService::class.java)
    private var uploadProfilePictureCall: Call? = null

    suspend fun uploadProfilePicture(file: File): String = withContext(Dispatchers.IO) {
        val imgurUploadUrl = "https://api.imgur.com/3/upload"
        val client = OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS).build()

        val requestBuilder = Request.Builder().header("Authorization",
            "Client-ID ${BuildConfig.IMGUR_CLIENT_ID}")

        // Delete previous profile Picture
        val imgurDeleteHash = config.imgurDeleteHash
        if (imgurDeleteHash.isNotEmpty()) {
            deleteImage(client, requestBuilder, imgurDeleteHash)
        }

        val avatarBytes = file.readBytes()

        val imageBodyPart = avatarBytes.toRequestBody("image/*jpg".toMediaTypeOrNull())
        val requestBody = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", "profile.jpg", imageBodyPart).build()
        val uploadRequest = requestBuilder.url(imgurUploadUrl).post(requestBody).build()

        try {
            uploadProfilePictureCall = client.newCall(uploadRequest)
            uploadProfilePictureCall!!.execute().use { response ->
                val responseBody = response.body

                if (responseBody != null && response.isSuccessful) {
                    val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
                    val jsonAdapter = moshi.adapter(ImgurUploadResponse::class.java)
                    val imgurUploadResponse = jsonAdapter.fromJson(responseBody.string())
                    // Not the response itself: its data carries the delete hash, which deletes the avatar.
                    log.info("imgur: response success={}", imgurUploadResponse?.success)
                    if (imgurUploadResponse?.success == true && imgurUploadResponse.data != null) {
                        config.imgurDeleteHash = imgurUploadResponse.data.deletehash
                        val avatarUrl = imgurUploadResponse.data.link
                        log.info("imgur: upload successful (${response.code})")
                        return@withContext avatarUrl
                    } else {
                        log.error("imgur: upload failed: response invalid")
                        analytics.logError(Exception(response.message), "Failed to upload profile picture: ImgUr")
                        throw Exception(response.message)
                    }
                } else {
                    val errorBody = responseBody?.readDiagnosticPrefix()
                    log.error("imgur: upload failed (${response.code}): ${response.message}, body: $errorBody")
                    analytics.logError(Exception(response.message), "Failed to upload profile picture: ImgUr")
                    throw Exception(response.message)
                }
            }
        } catch (e: Exception) {
            var canceled = false
            if (e is IOException) {
                canceled = "Canceled".equals(e.message, true)
                log.info("imgur: upload cancelled")
            }
            if (!canceled) {
                log.error("imgur: upload failed: ${e.message}", e)
                analytics.logError(e, "Failed to upload profile picture: ImgUr")
            }
            throw e
        }
    }

    private fun deleteImage(client: OkHttpClient, requestBuilder: Request.Builder, imgurDeleteHash: String) {
        val imgurDeleteUrl = "https://api.imgur.com/3/image/$imgurDeleteHash"
        val deleteRequest = requestBuilder.url(imgurDeleteUrl).delete().build()
        try {
            uploadProfilePictureCall = client.newCall(deleteRequest)
            uploadProfilePictureCall!!.execute().use { deleteResponse ->
                if (!deleteResponse.isSuccessful) {
                    // if we cannot delete it, the cause is probably because the IMGUR_CLIENT_* values
                    // are not specified
                    // for now, clear the delete hash to allow the next upload operation to succeed
                    log.info("imgur: attempt to delete last image failed: check IMGUR_CLIENT_* values")
                    config.imgurDeleteHash = ""
                    throw Exception(deleteResponse.message)
                } else {
                    log.info("imgur: delete successful")
                    config.imgurDeleteHash = ""
                }
            }
        } catch (e: Exception) {
            var canceled = false
            if (e is IOException) {
                canceled = "Canceled".equals(e.message, true)
                log.info("imgur: delete canceled")
            }
            if (!canceled) {
                analytics.logError(e, "Failed to delete profile picture: ImgUr")
                log.error("imgur: delete failed: {}", CredentialRedactor.redact(e.message.orEmpty()))
            }
            throw e
        }
    }

    fun cancelUploadRequest() {
        uploadProfilePictureCall?.cancel()
    }

    /**
     * Reads at most [limit] bytes of the body for logging, so that an unexpectedly large
     * (or endless) error response cannot be pulled into memory in full.
     */
    private fun ResponseBody.readDiagnosticPrefix(limit: Long = DIAGNOSTIC_BODY_LIMIT): String {
        val source = source()
        source.request(limit)
        return source.buffer.readUtf8(minOf(limit, source.buffer.size))
    }

    companion object {
        private const val DIAGNOSTIC_BODY_LIMIT = 8L * 1024
    }
} 