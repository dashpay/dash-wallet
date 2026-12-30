/*
 * Copyright 2020 Dash Core Group
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.schildbach.wallet.ui.main

import android.os.Bundle
import android.view.View
import androidx.annotation.StyleRes
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.activityViewModels
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet_test.R
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.dialogs.OffsetDialogFragment

/**
 * The Home history's multi-select "Filter transactions" sheet ([TransactionsFilterSheet]).
 * It reads and changes the filter in the activity's [MainViewModel] directly, so every
 * tap applies live and the sheet stays open until closed; a recreated sheet (rotation)
 * shows the current selection.
 */
@AndroidEntryPoint
class TransactionsFilterDialog : OffsetDialogFragment(R.layout.dialog_transactions_filter) {
    @StyleRes
    override val backgroundStyle: Int = R.style.PrimaryBackground
    override val expandToContent = true

    private val viewModel by activityViewModels<MainViewModel>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        (view as ComposeView).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val state by viewModel.txFilterState.collectAsState()
                // The sheet expands to its content (expandToContent), which on a short screen
                // or with large text can be taller than the window. Cap it below the usual
                // top offset with a FINITE height (the screen's, not the view's measure spec,
                // which may be unbounded) so the sheet's rows area scrolls instead of clipping.
                val maxHeight = LocalConfiguration.current.screenHeightDp.dp -
                    dimensionResource(org.dash.wallet.common.R.dimen.offset_dialog_margin_top)
                // DashWalletTheme provides the night-aware LocalDashColors.
                DashWalletTheme {
                    TransactionsFilterSheet(
                        state = state,
                        onAll = viewModel::selectAllTxFilters,
                        onToggle = viewModel::toggleTxFilter,
                        onOnly = viewModel::selectOnlyTxFilter,
                        onClose = ::dismiss,
                        modifier = Modifier.heightIn(max = maxHeight)
                    )
                }
            }
        }
    }
}
