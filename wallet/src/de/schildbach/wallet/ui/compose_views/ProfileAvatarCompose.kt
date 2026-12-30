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

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.transform.Transformation
import de.schildbach.wallet_test.BuildConfig
import org.dash.wallet.common.R
import org.dash.wallet.common.ui.avatar.ProfilePictureHelper
import org.dash.wallet.common.ui.avatar.ProfilePictureZoomTransformation
import androidx.core.net.toUri

/**
 * Compose port of [org.dash.wallet.common.ui.avatar.ProfilePictureDisplay]. Loads via Coil with
 * the same zoom-rect crop + circle crop, and falls back to a colored-circle-with-initial
 * placeholder matching [org.dash.wallet.common.ui.avatar.UserAvatarPlaceholderDrawable].
 *
 * Caller controls the size via [modifier] (e.g. `Modifier.size(128.dp)`).
 *
 * @param avatarHash the profile's hash of the picture. When given, a picture replaced at the same
 *   URL is loaded again ([avatarImageRequest]); without it the URL alone decides.
 */
@Composable
fun ProfileAvatar(
    avatarUrl: String?,
    username: String,
    modifier: Modifier = Modifier,
    avatarHash: ByteArray? = null
) {
    val url = avatarUrl?.takeIf { it.isNotEmpty() }
    // Avoid leaking user identifiers / profile-picture URLs to logcat in production builds.
    if (BuildConfig.DEBUG) {
        Log.d(LOG_TAG, "compose for $username url=${url ?: "<empty>"}")
    }

    Box(modifier = modifier.clip(CircleShape)) {
        AvatarPlaceholder(username = username, modifier = Modifier.fillMaxSize())

        if (url != null) {
            val context = LocalContext.current
            val parsed = remember(url) { url.toUri() }
            val zoomedRect = remember(url) { ProfilePictureHelper.extractZoomedRect(parsed) }
            val baseUrl = remember(url) { ProfilePictureHelper.removePicZoomParameter(parsed) }

            val transformations: List<Transformation> = remember(zoomedRect) {
                buildList {
                    zoomedRect?.let { add(ProfilePictureZoomTransformation(it)) }
                }
            }

            // By content: every read of a profile makes a new array.
            val hashKey = avatarHashKey(avatarHash)
            val request = remember(baseUrl, transformations, hashKey) {
                // No explicit .size(): AsyncImage infers the target from the composable's bounds,
                // so Coil downsamples during decode instead of loading the full-resolution image.
                val builder = avatarImageRequest(context, baseUrl, transformations, hashKey)
                if (BuildConfig.DEBUG) {
                    builder.listener(
                        onStart = { Log.d(LOG_TAG, "load start: $baseUrl") },
                        onSuccess = { _, _ -> Log.d(LOG_TAG, "load success: $baseUrl") },
                        onError = { _, result ->
                            Log.w(LOG_TAG, "load failed: $baseUrl", result.throwable)
                        }
                    )
                }
                builder.build()
            }

            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/** The content of an avatar hash as a key, or null when there is none. */
internal fun avatarHashKey(avatarHash: ByteArray?): String? =
    avatarHash?.takeIf { it.isNotEmpty() }?.joinToString("") { "%02x".format(it) }

/**
 * The request for the picture at [baseUrl]. With a [hashKey] ([avatarHashKey]) the hash is part of
 * both of Coil's cache keys, next to the URL, so another picture at the same URL is fetched.
 *
 * The memory key gets it as a parameter, not through `memoryCacheKey`: Coil uses an explicit key as
 * it is, without the [transformations] and the size, so two zooms of one picture would share it.
 */
internal fun avatarImageRequest(
    context: Context,
    baseUrl: Uri,
    transformations: List<Transformation>,
    hashKey: String?
): ImageRequest.Builder = ImageRequest.Builder(context)
    .data(baseUrl)
    .transformations(transformations)
    .crossfade(true)
    .apply {
        if (hashKey != null) {
            setParameter(AVATAR_HASH_PARAMETER, hashKey)
            // A space cannot be in a URL: never the key of a request without a hash.
            diskCacheKey("$baseUrl $hashKey")
        }
    }

private const val AVATAR_HASH_PARAMETER = "avatarHash"

private const val LOG_TAG = "ProfileAvatar"

@Composable
private fun AvatarPlaceholder(
    username: String,
    modifier: Modifier
) {
    val firstChar = username.firstOrNull()?.uppercaseChar() ?: '?'
    val bgColor = remember(firstChar) { computeAvatarBackground(firstChar) }
    val interRegular = remember {
        FontFamily(Font(R.font.inter_regular, FontWeight.Normal))
    }

    BoxWithConstraints(
        modifier = modifier
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center
    ) {
        val sizeDp = if (maxWidth < maxHeight) maxWidth else maxHeight
        val sizePx = with(LocalDensity.current) { sizeDp.toPx() }
        // Mirror UserAvatarPlaceholderDrawable's 30/64 ratio between text and avatar width.
        val fontSizeSp = with(LocalDensity.current) { (sizePx * FONT_SIZE_RATIO).toSp() }
        Text(
            text = firstChar.toString(),
            color = Color.White,
            style = TextStyle(
                fontFamily = interRegular,
                fontWeight = FontWeight.Normal,
                fontSize = fontSizeSp
            )
        )
    }
}

private const val FONT_SIZE_RATIO: Float = 30f / 64f

private fun computeAvatarBackground(firstChar: Char): Color {
    val ascii = firstChar.code.toFloat()
    val charIndex = if (ascii <= 57f) {
        // 48 == '0'; 36 == total supported chars (0-9 + A-Z)
        (ascii - 48f) / 36f
    } else {
        (ascii - 65f + 10f) / 36f
    }
    val hue = charIndex * 360f
    return Color.hsv(hue.coerceIn(0f, 360f), 0.3f, 0.6f)
}