/*
 * Copyright 2025 Dash Core Group.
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

package org.dash.wallet.common.ui.enter_amount

import android.content.res.Configuration
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.dash.wallet.common.R
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme

// Opacity applied to the keys when the keyboard is disabled, so it reads as inactive.
private const val DISABLED_KEY_ALPHA = 0.4f

/**
 * Updates an amount string based on a keyboard key press.
 *
 * Keys: "0"–"9" append a digit; "." appends the decimal separator (guarded against duplicates
 * and exceeding [maxDecimalPlaces]); "back" removes the last character (floor to "0"); "back_long"
 * resets to "0".
 */
fun processAmountKeyInput(current: String, key: String, maxDecimalPlaces: Int = 2): String {
    return when (key) {
        "back" -> if (current.length > 1) current.dropLast(1) else "0"
        "back_long" -> "0"
        "." -> if (current.contains('.')) current else "$current."
        else -> {
            val result = if (current == "0") key else current + key
            val dotIndex = result.indexOf('.')
            if (dotIndex != -1 && result.length - dotIndex - 1 > maxDecimalPlaces) current else result
        }
    }
}

/** Figma "Numeric keyboard" (Design system - Android 7639:286): the key height. */
val NUMERIC_KEY_HEIGHT = 50.dp

/** The smallest key height [numericKeyHeightFor] shrinks to on a short page. */
val NUMERIC_KEY_MIN_HEIGHT = 40.dp

/** Figma 7639:286: the gap between key rows and between the keys of a row. */
private val NUMERIC_KEY_GAP = 10.dp

/** Figma 7639:286: the panel's top and side padding, and the padding under its content. */
private val NUMERIC_PANEL_PADDING = 20.dp
private val NUMERIC_PANEL_BOTTOM_PADDING = 16.dp

/** Figma 7639:286 digits: Title L Regular, 20/25. */
private val NumericKeyTextStyle = MyTheme.Typography.TitleLarge.copy(fontSize = 20.sp, lineHeight = 25.sp)

/**
 * The share of a page's height the keypad panel may take, as in the design (Figma's 336 dp panel
 * on the 754 dp a 420 × 912 dp screen leaves under the payments header): see [numericKeyHeightFor].
 */
const val NUMERIC_KEYPAD_PAGE_SHARE = 0.45f

/**
 * The key height that keeps a keypad panel within [NUMERIC_KEYPAD_PAGE_SHARE] of [pageHeight],
 * the height the page holding it gets (not the screen's: system bars and a screen header take
 * their share first). [otherContentHeight] is what the panel holds besides the four key rows (its
 * paddings and gaps, and a primary button with its gap). [NUMERIC_KEY_HEIGHT] where the page has
 * room, never less than [NUMERIC_KEY_MIN_HEIGHT].
 */
fun numericKeyHeightFor(pageHeight: Dp, otherContentHeight: Dp): Dp {
    val keys = (pageHeight * NUMERIC_KEYPAD_PAGE_SHARE - otherContentHeight) / 4
    return keys.coerceIn(NUMERIC_KEY_MIN_HEIGHT, NUMERIC_KEY_HEIGHT)
}

/**
 * The height a [NumericKeyboardCompose] panel spends besides its four key rows: its top and bottom
 * padding and the three row gaps, plus [bottomSlotHeight] (a primary button and the gap above it).
 */
fun numericKeypadChromeHeight(bottomSlotHeight: Dp): Dp =
    NUMERIC_PANEL_PADDING + NUMERIC_PANEL_BOTTOM_PADDING + NUMERIC_KEY_GAP * 3 + bottomSlotHeight

/**
 * 4×3 numeric keyboard for amount entry — fires [onKeyInput] with "0"–"9", ".", "back", or "back_long".
 * Sized as Figma "Numeric keyboard" (Design system - Android 7639:286): [keyHeight] keys (50 dp by
 * default; [numericKeyHeightFor] shrinks them on a short page) 10 dp apart, 20 dp panel padding at
 * the top and sides and 16 dp under the content.
 *
 * The panel has rounded top corners only and is meant to sit flush with the screen's bottom edge.
 * [bottomSlot] is rendered inside the same panel below the keyboard rows — typically a primary
 * action button (e.g. Continue), which sets its own gap above it.
 *
 * When [enabled] is false the keys are dimmed and don't respond to taps (e.g. while offline). The
 * [bottomSlot] is not affected — it manages its own enabled state.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NumericKeyboardCompose(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    // Label shown on the decimal key (e.g. ',' for a German locale). Display only: the key
    // emitted through [onKeyInput] is always ".", so input handling stays locale-independent.
    decimalSeparator: Char = '.',
    keyHeight: Dp = NUMERIC_KEY_HEIGHT,
    bottomSlot: (@Composable ColumnScope.() -> Unit)? = null,
    onKeyInput: (String) -> Unit
) {
    val colors = LocalDashColors.current
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf(".", "0", "back")
    )

    Column(
        modifier = modifier
            .background(
                color = colors.backgroundSecondary,
                shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
            )
            .padding(
                start = NUMERIC_PANEL_PADDING,
                top = NUMERIC_PANEL_PADDING,
                end = NUMERIC_PANEL_PADDING,
                bottom = NUMERIC_PANEL_BOTTOM_PADDING
            )
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(NUMERIC_KEY_GAP)) {
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NUMERIC_KEY_GAP)
                ) {
                    row.forEach { key ->
                        val isBack = key == "back"
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(keyHeight)
                                .alpha(if (enabled) 1f else DISABLED_KEY_ALPHA)
                                .background(
                                    color = colors.backgroundSecondary,
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .then(
                                    if (enabled) {
                                        Modifier.combinedClickable(
                                            onClick = { onKeyInput(key) },
                                            onLongClick = if (isBack) {
                                                { onKeyInput("back_long") }
                                            } else {
                                                null
                                            }
                                        )
                                    } else {
                                        Modifier
                                    }
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isBack) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete_backward),
                                    contentDescription = null,
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(24.dp)
                                )
                            } else {
                                Text(
                                    text = if (key == ".") decimalSeparator.toString() else key,
                                    style = NumericKeyTextStyle,
                                    color = colors.textPrimary,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                }
            }
        }
        bottomSlot?.invoke(this)
    }
}

@Preview(name = "Numeric Keyboard Light", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Numeric Keyboard Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun NumericKeyboardPreview() {
    DashWalletTheme {
        NumericKeyboardPreviewContent()
    }
}

@Composable
private fun NumericKeyboardPreviewContent() {
    val colors = LocalDashColors.current
    Box(modifier = Modifier.background(colors.backgroundPrimary)) {
        Column(
            modifier = Modifier
                .width(393.dp)
                .height(336.dp)
                .background(color = colors.dashBlue)
                .padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.Top),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            NumericKeyboardCompose { }
        }
    }
}