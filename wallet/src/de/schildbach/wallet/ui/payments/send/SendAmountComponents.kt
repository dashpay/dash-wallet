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

package de.schildbach.wallet.ui.payments.send

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyTheme

// The amount page's From / To parts, shared by the External Send (MO-1121) and the username
// payment (MO-1246).

/** What a masked balance shows (PaymentHeaderView). */
internal const val HIDDEN_BALANCE = "**********"

/** The show / hide balance button, with PaymentHeaderView's icons and descriptions. */
@Composable
internal fun BalanceRevealToggle(revealed: Boolean, onToggle: () -> Unit) {
    val description = stringResource(
        if (revealed) org.dash.wallet.common.R.string.hide_balance else org.dash.wallet.common.R.string.show_balance
    )
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(
                if (revealed) org.dash.wallet.common.R.drawable.ic_show else org.dash.wallet.common.R.drawable.ic_hide
            ),
            contentDescription = null,
            tint = LocalDashColors.current.textTertiary,
            modifier = Modifier.size(20.dp)
        )
    }
}

/**
 * The From card's trailing part: the reveal toggle, [value] (with the Dash symbol when
 * [showDashSymbol]) over [secondary], then a chevron.
 */
@Composable
internal fun SourceBalanceTrailing(
    revealed: Boolean,
    onToggle: () -> Unit,
    value: String,
    showDashSymbol: Boolean,
    secondary: String?
) {
    val colors = LocalDashColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        BalanceRevealToggle(revealed = revealed, onToggle = onToggle)
        Spacer(modifier = Modifier.size(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(text = value, style = MyTheme.Typography.SubheadMedium, color = colors.textPrimary)
                if (showDashSymbol) {
                    Icon(
                        painter = painterResource(org.dash.wallet.common.R.drawable.ic_dash_d_black),
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
            if (secondary != null) {
                Text(text = secondary, style = MyTheme.Typography.BodySmall, color = colors.textSecondary)
            }
        }
        Spacer(modifier = Modifier.size(10.dp))
        RowChevron()
    }
}

/** The trailing 14 dp chevron of a From / To row. */
@Composable
internal fun RowChevron() {
    Icon(
        painter = painterResource(org.dash.wallet.common.R.drawable.ic_menu_row_arrow),
        contentDescription = null,
        tint = LocalDashColors.current.textTertiary,
        modifier = Modifier.size(14.dp)
    )
}

/** Figma 7059:48453: the From card over the To card, a small down-arrow badge between them. */
@Composable
internal fun FromToCardStack(
    from: @Composable ColumnScope.() -> Unit,
    to: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalDashColors.current
    Box(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            SendCard(from)
            SendCard(to)
        }
        // Figma btn-s (7059:48473): 30dp, centred on the 5dp gap between the cards.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 58.dp)
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.backgroundSecondary)
                .border(2.dp, colors.backgroundPrimary, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(org.dash.wallet.common.R.drawable.ic_arrow_downward_blue_24dp),
                contentDescription = null,
                tint = colors.dashBlue,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

/** A Figma "menu" card: secondary background, 20dp corners, 6dp padding. */
@Composable
internal fun SendCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LocalDashColors.current.backgroundSecondary, RoundedCornerShape(20.dp))
            .padding(6.dp),
        content = content
    )
}

/** Figma "Action item / Var 6" and "list-direction": icon, label over title, trailing content. */
@Composable
internal fun DirectionRow(
    @DrawableRes icon: Int,
    label: String,
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit
) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .then(modifier)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            modifier = Modifier.size(30.dp)
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 6.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            Text(text = label, style = MyTheme.Typography.Footnote, color = colors.textSecondary)
            Text(text = title, style = MyTheme.Typography.SubheadMedium, color = colors.textPrimary)
        }
        trailing()
    }
}

/** A source picker's radio. */
@Composable
internal fun SourceRadio(selected: Boolean) {
    val colors = LocalDashColors.current
    Box(
        modifier = Modifier
            .size(22.dp)
            .border(
                width = if (selected) 6.dp else 1.5.dp,
                color = if (selected) colors.dashBlue else colors.lightGray,
                shape = CircleShape
            )
    )
}
