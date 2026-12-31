/*
 * Copyright 2020 Dash Core Group.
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

package org.dash.wallet.common.ui.avatar

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.net.Uri
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Key
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.request.transition.Transition
import com.bumptech.glide.util.Util
import com.google.common.base.Stopwatch
import com.google.common.io.BaseEncoding
import org.dash.wallet.common.data.TxId
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.*
import java.util.concurrent.TimeUnit


class ProfilePictureHelper {

    companion object {

        private val log = LoggerFactory.getLogger(ProfilePictureHelper::class.java)

        private const val ZOOM_PARAM_KEY = "dashpay-profile-pic-zoom"

        /** Cap on the blocking raw-avatar fetch in [avatarBytesBlocking]. */
        private const val AVATAR_FETCH_TIMEOUT_SECONDS = 10L

        /**
         * The largest image [avatarBytesBlocking] reads into memory. A profile picture is a
         * few hundred kilobytes when the wallet uploaded it and a few megabytes when it is
         * a photo. Its address is any server's to answer, so the answer is not trusted to
         * be that small.
         */
        const val MAX_AVATAR_IMAGE_BYTES = 10L * 1024 * 1024

        fun avatarHashAndFingerprint(context: Context, pictureUrl: Uri, profileAvatarHash: ByteArray?, listener: OnResourceReadyListener? = null) {
            val watch = Stopwatch.createStarted()
            Glide.with(context)
                    .asFile()
                    .load(pictureUrl)
                    .into(object : CustomTarget<File>() {

                        override fun onResourceReady(resource: File, transition: Transition<in File>?) {
                            val serverAvatarHash = TxId.of(resource)
                            watch.stop()
                            val encoding = BaseEncoding.base64().omitPadding()
                            log.debug("server avatarHash: '{}', took {}", encoding.encode(serverAvatarHash.bytes), watch)
                            if (profileAvatarHash != null && !(profileAvatarHash contentEquals serverAvatarHash.bytes)) {
                                val profileAvatarHashBase64 = encoding.encode(TxId.wrap(profileAvatarHash).bytes)
                                log.info("server avatarHash ({}) doesn't match the profile avatarHash ({})", encoding.encode(serverAvatarHash.bytes), profileAvatarHashBase64)
                            }
                            val avatarFingerprint = CocoaImageDHash.of(BitmapFactory.decodeFile(resource.path))
                            listener?.apply {
                                onResourceReady(serverAvatarHash, avatarFingerprint)
                            }
                        }

                        override fun onLoadCleared(placeholder: Drawable?) {
                            listener?.apply {
                                onResourceReady(null, null)
                            }
                        }
                    })
        }

        /**
         * The RAW bytes of the avatar a profile names with [pictureUrl]. Needed
         * by the Kotlin-SDK profile write, which computes the avatar hash +
         * perceptual fingerprint Rust-side from the raw image instead of taking
         * the app's precomputed pair.
         *
         * The image is fetched from [avatarSourceUri], the address every screen
         * that shows the picture loads it from.
         *
         * BLOCKING (Glide's future) and bounded by [AVATAR_FETCH_TIMEOUT_SECONDS]
         * — background threads only. Returns null on any failure/timeout, and for
         * a download that is not a usable image ([imageBytesOrNull]); the profile
         * write then does not publish the picture.
         */
        fun avatarBytesBlocking(context: Context, pictureUrl: Uri): ByteArray? = try {
            imageBytesOrNull(
                Glide.with(context)
                    .asFile()
                    .load(avatarSourceUri(pictureUrl))
                    .submit()
                    .get(AVATAR_FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            )
        } catch (e: Exception) {
            log.warn("failed to fetch raw avatar bytes", e)
            null
        }

        /**
         * The bytes of the downloaded image [file], or null when it is not an image the
         * profile write can publish: it is empty, it is larger than [maxBytes], or it is not
         * a PNG, JPEG or GIF file ([hasPublishableImageSignature]).
         *
         * The size is checked on the file, before any of it is read: a server can answer a
         * picture's address with a file of any size, and reading that whole would take the
         * memory from the rest of the wallet.
         */
        fun imageBytesOrNull(file: File, maxBytes: Long = MAX_AVATAR_IMAGE_BYTES): ByteArray? {
            val length = file.length()
            if (length == 0L || length > maxBytes) {
                log.warn("the profile picture's download is {} bytes; an image of 1 to {} bytes is read", length, maxBytes)
                return null
            }
            val bytes = file.readBytes()
            if (!hasPublishableImageSignature(bytes)) {
                log.warn("the profile picture's download is not a PNG, JPEG or GIF file")
                return null
            }
            return bytes
        }

        /**
         * Whether [bytes] begin as a PNG, JPEG or GIF file. Those are the formats the Kotlin
         * SDK decodes to compute a picture's fingerprint (rs-platform-wallet builds the
         * `image` crate with these three only), and it tells them apart by these same
         * opening bytes. Anything else fails the whole profile write there: an image in
         * another format such as WebP, or the page a server answers with when the picture
         * is gone or needs a sign-in. A file that begins as one of the three and is damaged
         * further on is not caught here.
         */
        fun hasPublishableImageSignature(bytes: ByteArray): Boolean =
            PUBLISHABLE_IMAGE_SIGNATURES.any { signature ->
                bytes.size >= signature.size && signature.indices.all { bytes[it] == signature[it] }
            }

        /** The opening bytes of a PNG, a JPEG, and the two versions of a GIF file. */
        private val PUBLISHABLE_IMAGE_SIGNATURES = listOf(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
            "GIF87a".toByteArray(StandardCharsets.US_ASCII),
            "GIF89a".toByteArray(StandardCharsets.US_ASCII)
        )

        /**
         * Where the image of a profile picture is fetched from: [pictureUrl]
         * without the crop rectangle the app keeps in it ([setPicZoomParameter]).
         * That parameter is the wallet's own note, not part of the image's
         * address, and a server that refuses unknown query parameters would
         * refuse the download with it.
         */
        fun avatarSourceUri(pictureUrl: Uri): Uri = removePicZoomParameter(pictureUrl)

        fun setPicZoomParameter(uri: Uri, newValue: String): Uri {
            return setUriParameter(uri, ZOOM_PARAM_KEY, newValue)
        }

        private fun setUriParameter(uri: Uri, key: String, newValue: String): Uri {
            val newUriBuilder = uri.buildUpon()
            if (uri.getQueryParameter(key) == null) {
                newUriBuilder.appendQueryParameter(key, newValue)
            } else {
                newUriBuilder.clearQuery()
                for (param in uri.queryParameterNames) {
                    newUriBuilder.appendQueryParameter(param,
                            if (param == key) newValue else uri.getQueryParameter(param))
                }
            }
            return newUriBuilder.build()
        }

        fun extractZoomedRect(profilePicUri: Uri?): RectF? {
            val zoomedRectParam = profilePicUri?.getQueryParameter(ZOOM_PARAM_KEY)
            zoomedRectParam?.also {
                val zoomedRectStr = it.split(",")
                if (zoomedRectStr.size == 4) {
                    return RectF(
                            zoomedRectStr[0].toFloat(), zoomedRectStr[1].toFloat(),
                            zoomedRectStr[2].toFloat(), zoomedRectStr[3].toFloat()
                    )
                }
            }
            return null
        }

        fun removePicZoomParameter(url: String): Uri {
            return removePicZoomParameter(Uri.parse(url))
        }

        fun removePicZoomParameter(uri: Uri): Uri {
            return removeParameter(uri, ZOOM_PARAM_KEY)
        }

        @Suppress("SameParameterValue")
        private fun removeParameter(uri: Uri, key: String): Uri {
            val newUriBuilder = uri.buildUpon().clearQuery()
            for (param in uri.queryParameterNames) {
                newUriBuilder.appendQueryParameter(param,
                        if (param == key) {
                            continue
                        } else {
                            uri.getQueryParameter(param)
                        })
            }
            return newUriBuilder.build()
        }

        /**
         * Converts BigInteger to an 8 byte array removing the sign bit
         * more info: https://github.com/icon-project/icon-sdk-java/issues/8
         *
         * this handles cases where value is 9 or more bytes by using the
         * least significant 8 bytes.  It handles cases were value is less
         * than 8 bytes by padding the byte array with leading zeros.
         */
        fun toByteArray(value: BigInteger): ByteArray {
            val array = value.toByteArray()
            return if (array.size >= 8) {
                val srcPos = array.size - 8
                Arrays.copyOfRange(array, srcPos, array.size)
            } else {
                val bytes = ByteArray(8)
                System.arraycopy(array, 0, bytes, 8 - array.size, array.size)
                bytes
            }
        }
    }

    class Loader : RequestListener<Drawable> {
        override fun onLoadFailed(e: GlideException?, model: Any?, target: Target<Drawable>?,
                                  isFirstResource: Boolean): Boolean {
            return false
        }

        override fun onResourceReady(resource: Drawable?, model: Any?, target: Target<Drawable>?,
                                     dataSource: DataSource?, isFirstResource: Boolean): Boolean {
            return false
        }
    }

    class HashAndZoomSignature(private val hash: ByteArray?, private val zoomedRect: RectF?) : Key {

        private val ID = HashAndZoomSignature::class.java.canonicalName
        private val ID_BYTES = ID!!.toByteArray(StandardCharsets.UTF_8)

        override fun equals(other: Any?): Boolean {
            return (other is HashAndZoomSignature) && hashEquals(other) && zoomEquals(other)
        }

        private fun hashEquals(other: HashAndZoomSignature): Boolean {
            return if (hash != null) {
                return hash contentEquals other.hash
            } else {
                other.hash == null
            }
        }

        private fun zoomEquals(other: HashAndZoomSignature): Boolean {
            return if (zoomedRect != null) {
                return zoomedRect == other.zoomedRect
            } else {
                other.zoomedRect == null
            }
        }

        override fun hashCode(): Int {
            val hashHashCode = hash?.hashCode() ?: 0
            val zoomedRectHashCode = zoomedRect?.hashCode() ?: 0
            return Util.hashCode(ID.hashCode(), Util.hashCode(hashHashCode, zoomedRectHashCode))
        }

        override fun updateDiskCacheKey(messageDigest: MessageDigest) {
            messageDigest.update(ID_BYTES)
            hash?.apply {
                messageDigest.update(this)
            }
            zoomedRect?.apply {
                messageDigest.update(ByteBuffer.allocate(4).putFloat(left).array())
                messageDigest.update(ByteBuffer.allocate(4).putFloat(top).array())
                messageDigest.update(ByteBuffer.allocate(4).putFloat(right).array())
                messageDigest.update(ByteBuffer.allocate(4).putFloat(bottom).array())
            }
        }
    }

    interface OnResourceReadyListener {
        fun onResourceReady(avatarHash: TxId?, avatarFingerprint: BigInteger?)
    }
}