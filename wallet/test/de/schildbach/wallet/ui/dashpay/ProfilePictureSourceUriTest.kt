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
package de.schildbach.wallet.ui.dashpay

import android.app.Application
import android.net.Uri
import org.dash.wallet.common.ui.avatar.ProfilePictureHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ProfilePictureHelper.avatarSourceUri]: the address a profile picture's image is downloaded
 * from, for the digests the profile write publishes.
 *
 * A cropped picture's URL carries the crop rectangle as a query parameter of the wallet's own.
 * The download must leave it out, as every screen that shows the picture does: a server that
 * refuses unknown query parameters refuses the download with it, and a picture whose image
 * cannot be downloaded is not written.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ProfilePictureSourceUriTest {

    @Test
    fun theCropRectangle_isLeftOutOfTheDownloadAddress_andEveryOtherParameterIsKept() {
        val cropped = ProfilePictureHelper.setPicZoomParameter(
            Uri.parse("https://example.org/pictures/alice.png?size=large&v=2"),
            "0.1,0.2,0.8,0.9"
        )

        val source = ProfilePictureHelper.avatarSourceUri(cropped)

        assertNull(source.getQueryParameter("dashpay-profile-pic-zoom"))
        assertEquals("large", source.getQueryParameter("size"))
        assertEquals("2", source.getQueryParameter("v"))
        assertEquals("https://example.org/pictures/alice.png?size=large&v=2", source.toString())
    }

    @Test
    fun aCroppedPictureWithNoOtherParameter_isDownloadedFromItsBareAddress() {
        val cropped = ProfilePictureHelper.setPicZoomParameter(
            Uri.parse("https://example.org/alice.png"),
            "0,0,1,1"
        )

        assertEquals("https://example.org/alice.png", ProfilePictureHelper.avatarSourceUri(cropped).toString())
    }

    @Test
    fun aPictureThatWasNotCropped_isDownloadedFromItsOwnAddress() {
        val plain = Uri.parse("https://example.org/alice.png?id=7")

        assertEquals("https://example.org/alice.png?id=7", ProfilePictureHelper.avatarSourceUri(plain).toString())
    }
}
