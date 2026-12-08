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

package de.schildbach.wallet.ui.main

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import de.schildbach.wallet.transactions.TxFilterCategory
import de.schildbach.wallet.transactions.TxFilterGates
import de.schildbach.wallet.transactions.TxFilterUiState
import de.schildbach.wallet_test.R
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.components.Grabber
import org.dash.wallet.common.ui.components.LocalDashColors
import org.dash.wallet.common.ui.components.MyImages
import org.dash.wallet.common.ui.components.MyTheme
import org.dash.wallet.common.ui.components.TopNavBase

/** The row title of a filter [TxFilterCategory]. */
@StringRes
internal fun TxFilterCategory.titleRes(): Int = when (this) {
    TxFilterCategory.SENT -> R.string.sent_transactions
    TxFilterCategory.RECEIVED -> R.string.received_transactions
    TxFilterCategory.REWARDS -> R.string.transaction_filter_rewards
    TxFilterCategory.MASTERNODE -> R.string.transaction_filter_masternode
    TxFilterCategory.GIFT_CARD -> R.string.explore_filter_gift_cards
    TxFilterCategory.SHIELDED_SENT -> R.string.transaction_filter_shielded_sent
    TxFilterCategory.SHIELDED_RECEIVED -> R.string.transaction_filter_shielded_received
}

/**
 * The row icon of a filter [TxFilterCategory]. Rewards, Masternode and the two shielded
 * categories have no icon in the Figma sheet: the closest existing drawables are used.
 */
@DrawableRes
private fun TxFilterCategory.iconRes(): Int = when (this) {
    TxFilterCategory.SENT -> R.drawable.ic_filter_sent
    TxFilterCategory.RECEIVED -> R.drawable.ic_filter_received
    TxFilterCategory.REWARDS -> R.drawable.ic_dash_blue_filled
    TxFilterCategory.MASTERNODE -> R.drawable.ic_menu_masternode_keys
    TxFilterCategory.GIFT_CARD -> R.drawable.ic_filter_gift_card
    TxFilterCategory.SHIELDED_SENT, TxFilterCategory.SHIELDED_RECEIVED -> R.drawable.ic_shielded_balance
}

/**
 * The "Filter transactions" bottom sheet (Figma DashPay/Android 39493:24697, with the
 * dashwallet-ios rows, "Only" buttons and logic by product decision): an "All" row, then
 * one row per offered category ([TxFilterUiState.offered]) with an "Only" button and a
 * checkbox. Every tap applies at once through the callbacks; the sheet stays open.
 * No opaque root background: the hosting OffsetDialogFragment draws the sheet.
 *
 * The grabber and nav bar stay fixed; the rows scroll when the sheet is taller than
 * [modifier] allows (a short screen, large text): the host caps the height, and the rows
 * area is weighted, not filling, so it shrinks to fit and scrolls instead of clipping.
 */
@Composable
fun TransactionsFilterSheet(
    state: TxFilterUiState,
    onAll: () -> Unit,
    onToggle: (TxFilterCategory) -> Unit,
    onOnly: (TxFilterCategory) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Grabber()
        TopNavBase(
            leadingPart = false,
            title = stringResource(R.string.wallet_transactions_options_filter),
            trailingIcon = MyImages.NavBarClose,
            trailingContentDescription = stringResource(org.dash.wallet.common.R.string.button_close),
            onTrailingClick = onClose
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                // Lets the View-based bottom sheet see this scroll, so dragging the rows
                // scrolls them instead of dragging the sheet away.
                .nestedScroll(rememberNestedScrollInteropConnection())
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, top = 10.dp, end = 20.dp, bottom = 40.dp)
        ) {
            FilterCard(state, onAll, onToggle, onOnly)
        }
    }
}

/** The white "Action item list" card: the All row, then one row per offered category. */
@Composable
private fun FilterCard(
    state: TxFilterUiState,
    onAll: () -> Unit,
    onToggle: (TxFilterCategory) -> Unit,
    onOnly: (TxFilterCategory) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LocalDashColors.current.backgroundSecondary, RoundedCornerShape(20.dp))
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        FilterRow(
            title = stringResource(R.string.all_transactions),
            iconRes = R.drawable.ic_filter_all,
            checked = state.allSelected,
            onToggle = onAll,
            onOnly = null
        )
        for (category in state.offered) {
            FilterRow(
                title = stringResource(category.titleRes()),
                iconRes = category.iconRes(),
                checked = category in state.selected,
                onToggle = { onToggle(category) },
                onOnly = { onOnly(category) }
            )
        }
    }
}

/** One "Action item" row: 30dp icon, title, optional "Only" button, checkbox. */
@Composable
private fun FilterRow(
    title: String,
    @DrawableRes iconRes: Int,
    checked: Boolean,
    onToggle: () -> Unit,
    onOnly: (() -> Unit)?
) {
    val colors = LocalDashColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier
                .padding(end = 10.dp)
                .size(30.dp)
        )
        Text(
            text = title,
            style = MyTheme.Typography.SubheadMedium,
            color = colors.textPrimary,
            modifier = Modifier
                .weight(1f)
                .padding(start = 4.dp)
        )
        Row(
            modifier = Modifier.padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onOnly != null) {
                val onlyDescription = stringResource(R.string.transaction_filter_only_description, title)
                Text(
                    text = stringResource(R.string.transaction_filter_only),
                    style = MyTheme.Typography.SubheadMedium,
                    color = colors.dashBlue,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button, onClick = onOnly)
                        .semantics { contentDescription = onlyDescription }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Box(modifier = Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                FilterCheckbox(checked)
            }
        }
    }
}

/** The 22dp checkmark box: blue and ticked when checked, outlined otherwise (DashCheckbox look). */
@Composable
private fun FilterCheckbox(checked: Boolean) {
    val colors = LocalDashColors.current
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(RoundedCornerShape(6.dp))
            .border(1.5.dp, if (checked) colors.dashBlue else colors.darkerGray50, RoundedCornerShape(6.dp))
            .background(if (checked) colors.dashBlue else Color.Transparent),
        contentAlignment = Alignment.Center
    ) {
        if (checked) {
            Icon(
                painter = painterResource(org.dash.wallet.common.R.drawable.ic_checkmark_blue),
                // The row is the toggleable control and states "checked" itself.
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFFF5F6F7, widthDp = 393, name = "Filter transactions")
@Composable
private fun TransactionsFilterSheetPreview() {
    DashWalletTheme {
        TransactionsFilterSheet(
            state = TxFilterUiState(
                selected = setOf(TxFilterCategory.SENT, TxFilterCategory.SHIELDED_SENT),
                gates = TxFilterGates(hasRewards = true, hasMasternode = true)
            ),
            onAll = {},
            onToggle = {},
            onOnly = {},
            onClose = {}
        )
    }
}
