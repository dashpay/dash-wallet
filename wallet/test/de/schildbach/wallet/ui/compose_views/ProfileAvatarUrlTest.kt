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

package de.schildbach.wallet.ui.compose_views

import android.app.Application
import android.graphics.RectF
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageRequest
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.ui.payments.username.NetworkResults
import de.schildbach.wallet.ui.payments.username.SendToUsernameScreen
import de.schildbach.wallet.ui.payments.username.SendToUsernameUIState
import de.schildbach.wallet.ui.payments.username.UsernameRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.dash.wallet.common.ui.avatar.ProfilePictureHelper
import org.dash.wallet.common.ui.avatar.ProfilePictureZoomTransformation
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A picture's URL is another user's text: whatever it is, it never throws, and only a valid crop is used. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class ProfileAvatarUrlTest {
    private val picture = "https://example.com/a.png"
    private val invalidCrops = listOf(
        "", ",,,", "bad,0,1,1", "0,0,1,bad", "0,0,1", "0,0,1,1,1", "0,0,1,1,",
        "NaN,0,1,1", "0,0,Infinity,1", "0,-Infinity,1,1", "0,0,1,1e39", "%zz,0,1,1", "%00,%ff,1,1"
    )
    private val opaque = listOf("mailto:x", "foo:bar", "mailto:x?dashpay-profile-pic-zoom=0,0,1,1")

    private val requests = mutableListOf<ImageRequest>()

    // The test's own frames: the app's frame clock does not outlive a Robolectric test.
    private val frameClock = BroadcastFrameClock()
    private val recomposer = Recomposer(Dispatchers.Unconfined + frameClock)

    /** Coil's own loader, which records what it is asked for and loads nothing. */
    @Before
    fun setUp() {
        CoroutineScope(Dispatchers.Unconfined + frameClock).launch { recomposer.runRecomposeAndApplyChanges() }
        val recorder = Interceptor { chain ->
            requests += chain.request
            ErrorResult(null, chain.request, IllegalStateException("not loaded"))
        }
        Coil.setImageLoader(
            ImageLoader.Builder(ApplicationProvider.getApplicationContext<Application>())
                .interceptorDispatcher(Dispatchers.Unconfined)
                .components { add(recorder) }
                .build()
        )
    }

    @After
    fun tearDown() {
        recomposer.cancel()
        Coil.reset()
    }

    private fun zoomed(crop: String) = "$picture?v=1&dashpay-profile-pic-zoom=$crop"

    @Test
    fun `an invalid crop is the whole picture`() {
        for (crop in invalidCrops) {
            assertNull(crop, ProfilePictureHelper.extractZoomedRect(zoomed(crop).toUri()))
            assertEquals("$picture?v=1", ProfilePictureHelper.removePicZoomParameter(zoomed(crop)).toString())
        }
        for (url in listOf(picture, "", "?", "a b", "https://", "$picture?dashpay-profile-pic-zoom")) {
            assertNull(url, ProfilePictureHelper.extractZoomedRect(url.toUri()))
        }
        assertNull(ProfilePictureHelper.extractZoomedRect(null))
    }

    @Test
    fun `an opaque URI has no crop and stays as it is`() {
        for (url in opaque) {
            assertNull(url, ProfilePictureHelper.extractZoomedRect(url.toUri()))
            assertEquals(url, ProfilePictureHelper.removePicZoomParameter(url).toString())
        }
    }

    @Test
    fun `a parameter that cannot be read back does not throw`() {
        for (query in listOf("&&", "=", "a", "a+b=1", "%zz=1", "%=%", "a=%ff", "a=1&a=2", "\uD800=\uD800")) {
            val url = "$picture?$query&dashpay-profile-pic-zoom=0,0,1,1"
            assertEquals(query, RectF(0f, 0f, 1f, 1f), ProfilePictureHelper.extractZoomedRect(url.toUri()))
            assertNull(ProfilePictureHelper.extractZoomedRect(ProfilePictureHelper.removePicZoomParameter(url)))
        }
    }

    @Test
    fun `a valid crop is used as it is written`() {
        val crops = mapOf(
            "0,0,1,1" to RectF(0f, 0f, 1f, 1f),
            "0.1,0.25,0.5,1.0E-1" to RectF(0.1f, 0.25f, 0.5f, 0.1f),
            " 0 ,0f,1d,%201" to RectF(0f, 0f, 1f, 1f),
            "-0.5,0,2,1" to RectF(-0.5f, 0f, 2f, 1f)
        )
        crops.forEach { (crop, rect) ->
            assertEquals(crop, rect, ProfilePictureHelper.extractZoomedRect(zoomed(crop).toUri()))
        }
        val written = ProfilePictureHelper.setPicZoomParameter(picture.toUri(), "0.1,0.2,0.3,0.4")
        assertEquals(RectF(0.1f, 0.2f, 0.3f, 0.4f), ProfilePictureHelper.extractZoomedRect(written))
        assertEquals(picture.toUri(), ProfilePictureHelper.removePicZoomParameter(written))
    }

    /** What [content] asks Coil for, once composed and laid out. */
    private fun requested(content: @Composable () -> Unit): ImageRequest {
        requests.clear()
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent(recomposer) { DashWalletTheme { content() } }
            repeat(5) { frame ->
                shadowOf(Looper.getMainLooper()).idle()
                Snapshot.sendApplyNotifications()
                frameClock.sendFrame(frame * 16_000_000L)
                composeRoot(activity.get()).measureAndLayoutForTest()
            }
        }
        return requests.first()
    }

    private fun composeRoot(activity: ComponentActivity): RootForTest {
        fun find(view: View): RootForTest? = view as? RootForTest
            ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull { find(it) }
        return checkNotNull(find(activity.window.decorView)) { "no Compose root" }
    }

    private fun avatar(url: String) = requested { ProfileAvatar(url, "bob", Modifier.size(40.dp)) }

    @Test
    fun `the avatar shows whatever the URL is`() {
        for (crop in listOf("bad,0,1,1", "NaN,0,1,1", "0,0,1")) {
            val request = avatar(zoomed(crop))
            assertEquals(crop, "$picture?v=1".toUri(), request.data)
            assertEquals(crop, 0, request.transformations.size)
        }
        for (url in opaque) assertEquals(Uri.parse(url), avatar(url).data)

        val zoom = avatar(zoomed("0,0,0.5,0.5")).transformations.single()
        assertEquals(ProfilePictureZoomTransformation(RectF(0f, 0f, 0.5f, 0.5f)).cacheKey, zoom.cacheKey)
    }

    @Test
    fun `a username row asks for the picture of its profile's hash`() {
        val hash = ByteArray(32) { 7 }
        val row = UsernameRow(
            UsernameSearchResult("bob", DashPayProfile("id", "bob", avatarUrl = picture, avatarHash = hash), null, null)
        )
        val uiStates = listOf(
            SendToUsernameUIState(contacts = listOf(row)),
            SendToUsernameUIState(network = NetworkResults.Loaded(listOf(row)))
        )
        for (uiState in uiStates) {
            val request = requested {
                SendToUsernameScreen(uiState, onBack = {}, onQueryChanged = {}, onRetry = {}, onRowClick = {})
            }
            val expected = avatarImageRequest(request.context, picture.toUri(), emptyList(), avatarHashKey(hash))
                .build()
            assertEquals(expected.diskCacheKey, request.diskCacheKey)
            assertEquals(expected.parameters, request.parameters)
        }
    }
}
