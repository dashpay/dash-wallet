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
import android.content.Context
import android.graphics.RectF
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import coil.ImageLoader
import coil.compose.DefaultModelEqualityDelegate
import coil.decode.DataSource
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.dash.wallet.common.ui.avatar.ProfilePictureZoomTransformation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

/** MO-1244: a picture replaced at the same URL is told apart by its hash in both of Coil's caches. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class AvatarImageRequestTest {
    /** Coil resumes on the main thread, which each test here blocks: its loads run elsewhere. */
    @get:Rule
    val mainRule = MainCoroutineRule(UnconfinedTestDispatcher())

    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    // Not https: Coil reuses an https picture only with its TLS handshake, which this server has not.
    private val url = Uri.parse("http://example.com/avatar.png")
    private val hashA = ByteArray(32) { 1 }
    private val hashB = ByteArray(32) { 2 }
    private val zoomA = ProfilePictureZoomTransformation(RectF(0f, 0f, 1f, 1f))
    private val zoomB = ProfilePictureZoomTransformation(RectF(0f, 0f, 0.5f, 0.5f))
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
    )
    private lateinit var loader: ImageLoader

    /** A real Coil loader over a server that always answers, with a picture that may be cached. */
    @Before
    fun setUp() {
        loader = ImageLoader.Builder(context)
            .dispatcher(Dispatchers.Default)
            .interceptorDispatcher(Dispatchers.Default)
            .memoryCache { MemoryCache.Builder(context).maxSizeBytes(10_000_000).build() }
            .diskCache { DiskCache.Builder().directory(folder.root).maxSizeBytes(10_000_000).build() }
            .okHttpClient(
                OkHttpClient.Builder().addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Cache-Control", "max-age=3600")
                        .sentRequestAtMillis(System.currentTimeMillis())
                        .receivedResponseAtMillis(System.currentTimeMillis())
                        .body(png.toResponseBody("image/png".toMediaType()))
                        .build()
                }.build()
            )
            .build()
    }

    @After
    fun tearDown() = loader.shutdown()

    private fun request(hash: ByteArray?, vararg zoom: ProfilePictureZoomTransformation) =
        avatarImageRequest(context, url, zoom.toList(), avatarHashKey(hash)).build()

    private fun load(request: ImageRequest): SuccessResult = runBlocking {
        val result = withTimeout(20_000) {
            loader.execute(request.newBuilder().size(60).allowHardware(false).build())
        }
        result as? SuccessResult ?: throw AssertionError("not loaded", (result as ErrorResult).throwable)
    }

    @Test
    fun `another hash at the same URL is fetched, the same one is served from memory`() {
        val first = load(request(hashA))
        assertEquals(DataSource.NETWORK, first.dataSource)
        assertEquals(DataSource.MEMORY_CACHE, load(request(hashA.copyOf())).dataSource)

        val replaced = load(request(hashB))
        assertEquals(DataSource.NETWORK, replaced.dataSource)
        assertNotEquals(first.memoryCacheKey, replaced.memoryCacheKey)
        assertNotEquals(first.diskCacheKey, replaced.diskCacheKey)
    }

    @Test
    fun `after memory is cleared only the picture with the same hash comes from the disk`() {
        load(request(hashA))
        loader.memoryCache?.clear()
        assertEquals(DataSource.DISK, load(request(hashA.copyOf())).dataSource)
        assertEquals(DataSource.NETWORK, load(request(hashB)).dataSource)
    }

    @Test
    fun `another zoom has its own memory entry and shares the downloaded file`() {
        val first = load(request(hashA, zoomA))
        val other = load(request(hashA, zoomB))
        assertEquals("not the first zoom's bitmap", DataSource.DISK, other.dataSource)
        assertNotEquals(first.memoryCacheKey, other.memoryCacheKey)
        assertEquals(first.diskCacheKey, other.diskCacheKey)
    }

    @Test
    fun `without a hash the request is as before`() {
        listOf(null, ByteArray(0)).forEach { none ->
            val request = request(none, zoomA)
            val before = ImageRequest.Builder(context)
                .data(url)
                .transformations(listOf(zoomA))
                .crossfade(true)
                .build()
            assertEquals(before, request)
            assertNull(request.memoryCacheKey)
            assertNull(request.diskCacheKey)
            assertEquals(0, request.parameters.size)
        }
        val plain = load(request(null))
        assertEquals(MemoryCache.Key(url.toString()), plain.memoryCacheKey)
        assertEquals(url.toString(), plain.diskCacheKey)
        // The picture cached without a hash is not served for one.
        assertEquals(DataSource.NETWORK, load(request(hashA)).dataSource)
    }

    @Test
    fun `AsyncImage loads again for another hash only`() {
        val equality = DefaultModelEqualityDelegate
        assertEquals(true, equality.equals(request(hashA), request(hashA.copyOf())))
        assertEquals(false, equality.equals(request(hashA), request(hashB)))
    }
}
