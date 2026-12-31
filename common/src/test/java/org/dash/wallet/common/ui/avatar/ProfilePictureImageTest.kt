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

package org.dash.wallet.common.ui.avatar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * [ProfilePictureHelper.imageBytesOrNull]: what of a downloaded profile picture is read into
 * memory and handed to the profile write.
 *
 * The picture's address is any server's to answer. A download larger than the limit is not
 * read at all, an empty one is no image, and neither is one that is not a PNG, JPEG or GIF
 * file: the Kotlin SDK decodes those three only, and anything else fails the whole write
 * there. All of them are "no image", and the profile write then does not publish the picture.
 */
class ProfilePictureImageTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

    /** A download of [size] bytes that begins with [signature]. */
    private fun download(size: Int, signature: ByteArray = png): File = download(
        ByteArray(size) { if (it < signature.size) signature[it] else (it % 251).toByte() }
    )

    private fun download(content: ByteArray): File = folder.newFile().apply { writeBytes(content) }

    @Test
    fun anImageWithinTheLimit_isReadWhole() {
        val file = download(64)

        assertArrayEquals(file.readBytes(), ProfilePictureHelper.imageBytesOrNull(file, maxBytes = 64))
    }

    @Test
    fun aDownloadOneByteOverTheLimit_isNotRead() {
        assertNull(ProfilePictureHelper.imageBytesOrNull(download(65), maxBytes = 64))
    }

    @Test
    fun anEmptyDownload_isNoImage() {
        assertNull(ProfilePictureHelper.imageBytesOrNull(download(0), maxBytes = 64))
    }

    @Test
    fun withNoLimitGiven_aDownloadOverTheDefaultLimit_isNotRead() {
        // A sparse file: its length is the default limit plus one byte, and none of it is read.
        val file = folder.newFile()
        RandomAccessFile(file, "rw").use { it.setLength(ProfilePictureHelper.MAX_AVATAR_IMAGE_BYTES + 1) }

        assertNull(ProfilePictureHelper.imageBytesOrNull(file))
    }

    @Test
    fun aPng_aJpeg_andBothGifVersions_areImages() {
        for (signature in listOf(png, jpeg, "GIF87a".toByteArray(), "GIF89a".toByteArray())) {
            val file = download(64, signature)

            assertArrayEquals(file.readBytes(), ProfilePictureHelper.imageBytesOrNull(file))
        }
    }

    @Test
    fun thePageAServerAnswersWithInsteadOfThePicture_isNoImage() {
        val page = "<!DOCTYPE html><html><body>Sign in to continue</body></html>".toByteArray()

        assertNull(ProfilePictureHelper.imageBytesOrNull(download(page)))
    }

    @Test
    fun anImageInAFormatTheSdkDoesNotDecode_isNoImage() {
        val webp = "RIFF".toByteArray() + byteArrayOf(0x24, 0, 0, 0) + "WEBPVP8 ".toByteArray() + ByteArray(32)

        assertNull(ProfilePictureHelper.imageBytesOrNull(download(webp)))
    }

    @Test
    fun aDownloadShorterThanAnySignature_orOnlyTheStartOfOne_isNoImage() {
        assertNull(ProfilePictureHelper.imageBytesOrNull(download(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))))
        assertNull(ProfilePictureHelper.imageBytesOrNull(download(png.copyOf(7))))
        assertFalse(ProfilePictureHelper.hasPublishableImageSignature(ByteArray(0)))
    }
}
