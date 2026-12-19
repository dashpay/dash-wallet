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

package de.schildbach.wallet.install

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import de.schildbach.wallet_test.BuildConfig
import de.schildbach.wallet_test.R
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.FeatureTopText
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme

/**
 * The only screen of an install that lacks its native libraries (see
 * [WalletAppComponentFactory]): it stands in for every activity and sends the
 * user to Google Play. It is not declared in the manifest; the factory
 * instantiates it in place of whichever activity the system asked for, so it runs
 * under that activity's manifest entry.
 */
class IncompleteInstallActivity : ComponentActivity() {

    /** Set when the Play Store app could not be opened; the screen then shows [playWebUrl]. */
    private var playUnavailable by mutableStateOf(false)

    private val playWebUrl: String
        get() = "https://play.google.com/store/apps/details?id=$packageName"

    override fun onCreate(savedInstanceState: Bundle?) {
        // The declared activity's theme may be translucent or a splash; use the app theme.
        setTheme(R.style.My_Theme)
        super.onCreate(savedInstanceState)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        setContent {
            DashWalletTheme {
                if (IS_PLAY_BUILD) {
                    IncompleteInstallScreen(
                        title = stringResource(R.string.incomplete_install_title),
                        message = stringResource(R.string.incomplete_install_message),
                        playUnavailableUrl = playWebUrl.takeIf { playUnavailable },
                        onOpenPlay = ::openGooglePlay
                    )
                } else {
                    // Only the prod flavor is published on Google Play; a Play link
                    // for a test build would lead nowhere.
                    IncompleteInstallScreen(
                        title = stringResource(R.string.incomplete_install_title_test_build),
                        message = stringResource(R.string.incomplete_install_message_test_build),
                        playUnavailableUrl = null,
                        onOpenPlay = null
                    )
                }
            }
        }
    }

    /**
     * Opens the listing in the Play Store app only. This screen tells the user
     * where to get a working copy of a wallet, so it never hands the link to
     * whichever other store or browser claims `market://`; without the Play
     * Store app, the screen shows the official address instead.
     */
    private fun openGooglePlay() {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName"))
            .setPackage(PLAY_STORE_PACKAGE)
        try {
            startActivity(market)
        } catch (e: ActivityNotFoundException) {
            playUnavailable = true
        }
    }

    private companion object {
        const val PLAY_STORE_PACKAGE = "com.android.vending"
        val IS_PLAY_BUILD = BuildConfig.FLAVOR == "prod"
    }
}

/**
 * @param playUnavailableUrl shown, selectable, when the Play Store app could not be opened
 * @param onOpenPlay the Play button's action; null hides the button (builds not on Play)
 */
@Composable
private fun IncompleteInstallScreen(
    title: String,
    message: String,
    playUnavailableUrl: String?,
    onOpenPlay: (() -> Unit)?
) {
    val colors = LocalDashColors.current
    val scrollState = rememberScrollState()
    // The note appears below the message; bring it into view at large font sizes.
    LaunchedEffect(playUnavailableUrl) {
        if (playUnavailableUrl != null) {
            withFrameNanos { } // let the note be laid out so maxValue includes it
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.backgroundPrimary)
            .systemBarsPadding()
            .padding(horizontal = 20.dp, vertical = 20.dp)
    ) {
        // The text takes the space above the button and scrolls inside it, so with
        // large accessibility text the button (the screen's only action) and the
        // whole uninstall warning both stay reachable.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Column(modifier = Modifier.verticalScroll(scrollState)) {
                FeatureTopText(heading = title, text = message)
                if (playUnavailableUrl != null) {
                    Spacer(modifier = Modifier.height(16.dp))
                    SelectionContainer {
                        Text(
                            text = stringResource(R.string.incomplete_install_play_unavailable, playUnavailableUrl),
                            style = MyTheme.Body2Regular,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
        if (onOpenPlay != null) {
            Spacer(modifier = Modifier.height(16.dp))
            // Not DashButton: its height is fixed, which clips the label at large
            // font sizes. This one has a minimum height and wraps its label.
            Button(
                onClick = onOpenPlay,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.dashBlue, contentColor = Color.White),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                elevation = null
            ) {
                Text(
                    text = stringResource(R.string.incomplete_install_open_play),
                    style = MyTheme.OverlineSemibold,
                    fontSize = 16.sp,
                    lineHeight = 22.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Preview
@Composable
private fun IncompleteInstallScreenPreview() {
    DashWalletTheme {
        IncompleteInstallScreen(
            title = stringResource(R.string.incomplete_install_title),
            message = stringResource(R.string.incomplete_install_message),
            playUnavailableUrl = "https://play.google.com/store/apps/details?id=hashengineering.darkcoin.wallet",
            onOpenPlay = {}
        )
    }
}
