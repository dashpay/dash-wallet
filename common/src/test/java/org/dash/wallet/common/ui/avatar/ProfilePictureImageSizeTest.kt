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
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * [ProfilePictureHelper.imageBytesOrNull]: how much of a downloaded profile picture is read
 * into memory for the profile write.
 *
 * The picture's address is any server's to answer. A download larger than the limit is not
 * read at all, and an empty one is no image: both are "no image", and the profile write then
 * does not publish the picture.
 */
class ProfilePictureImageSizeTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun download(size: Int): File =
        folder.newFile().apply { writeBytes(ByteArray(size) { (it % 251).toByte() }) }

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
}
