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

package de.schildbach.wallet.ui.more.connections

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import de.schildbach.wallet.Constants
import de.schildbach.wallet_test.R
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.ui.compose_views.ApproveConnectionDialog
import de.schildbach.wallet.ui.compose_views.ConnectionDetailsDialog
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.main.MainViewModel
import de.schildbach.wallet.ui.more.connections.sign.openSignRequest
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.scan.ScanActivity

/**
 * Hosts the DashConnect "Connections" screen (MO-945).
 */
@AndroidEntryPoint
class ConnectionsFragment : Fragment() {
    private val viewModel: ConnectionsViewModel by viewModels()
    // Hosts the shared create-username flow (and its mix-first prompt), as Join DashPay does.
    private val mainViewModel: MainViewModel by activityViewModels()
    // A list row's Disconnect confirmation; one at a time, and dropped on lock like the details sheet's.
    private var rowDisconnect: Job? = null
    private val scanDialog = MutableStateFlow<ConnectionsViewModel.ScanOutcome?>(null)

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringExtra(ScanActivity.INTENT_EXTRA_RESULT)?.let { qrContent ->
                if (!findNavController().openSignRequest(qrContent)) viewModel.onQrScanned(qrContent)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        return ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                DashWalletTheme {
                    ConnectionsScreen(
                        uiStateFlow = viewModel.uiState,
                        onRetryClick = viewModel::retryConnections,
                        onBackClick = { findNavController().popBackStack() },
                        onScanClick = { launchScanner() },
                        onConnectionClick = viewModel::openConnection,
                        onDisconnectClick = ::disconnectFromRow,
                        onReconnectClick = { launchScanner() },
                        onDismissSharedKeys = viewModel::dismissSharedProfileKeys,
                        onRevokeSharedKeys = viewModel::revokeSharedProfileKeys,
                        onTabSelected = viewModel::selectTab,
                        onCreateUsernameClick = {
                            mainViewModel.logEvent(AnalyticsConstants.UsersContacts.JOIN_DASHPAY)
                            mainViewModel.joinDashPay()
                        }
                    )
                    val dialog by scanDialog.collectAsState()
                    when (val shown = dialog) {
                        is ConnectionsViewModel.ScanOutcome.IdentityMismatch ->
                            IdentityMismatchDialog(shown) { viewModel.resetScanOutcome(shown) }
                        is ConnectionsViewModel.ScanOutcome.NeedsNewerWallet -> UpdateAppDialog(
                            onOpenStore = {
                                viewModel.resetScanOutcome(shown)
                                openStore()
                            },
                            onDismiss = { viewModel.resetScanOutcome(shown) }
                        )
                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val host = activity as? LockScreenActivity
        val foreground = ConnectionForegroundObserver(requireContext(), viewModel::onForegroundChanged)
        viewLifecycleOwner.lifecycle.addObserver(foreground)
        viewModel.bindWalletUnlockCheck {
            host != null && !host.walletLocked.value && !host.lockScreenDisplayed && foreground.isDeviceAvailable()
        }
        viewModel.bindWalletLockState(host?.walletLocked ?: kotlinx.coroutines.flow.MutableStateFlow(true)) {
            // Also a lock that came up on another screen of the app.
            host?.let { it.walletLockGeneration + it.lockCount } ?: -1L
        }

        if (savedInstanceState == null) {
            // Scanner routes default to no callback; only an app-opening URL opts in.
            arguments?.getString(ARG_SCANNED_URI)?.let { uri ->
                val openedFromUrl = arguments?.getBoolean(ARG_OPENED_FROM_URL) == true
                arguments?.remove(ARG_SCANNED_URI)
                arguments?.remove(ARG_OPENED_FROM_URL)
                if (openedFromUrl) viewModel.onUrlOpened(uri) else viewModel.onQrScanned(uri)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.scanOutcome.collect { outcome ->
                    when (outcome) {
                        is ConnectionsViewModel.ScanOutcome.ConnectionRequested -> {
                            viewModel.resetScanOutcome()
                        }
                        is ConnectionsViewModel.ScanOutcome.Error -> {
                            Toast.makeText(
                                requireContext(),
                                getString(R.string.dash_connect_error, outcome.message ?: ""),
                                Toast.LENGTH_LONG
                            ).show()
                            viewModel.resetScanOutcome()
                        }
                        is ConnectionsViewModel.ScanOutcome.LegacyCodeRefused -> {
                            Toast.makeText(requireContext(), R.string.dash_connect_legacy_code_refused, Toast.LENGTH_LONG).show()
                            viewModel.resetScanOutcome()
                        }
                        is ConnectionsViewModel.ScanOutcome.IdentityMismatch,
                        is ConnectionsViewModel.ScanOutcome.NeedsNewerWallet,
                        is ConnectionsViewModel.ScanOutcome.Idle -> Unit
                    }
                }
            }
        }
        if (host != null) {
            viewLifecycleOwner.lifecycleScope.launch {
                scanDialogToShow(
                    viewModel.scanOutcome,
                    host.lifecycle,
                    viewLifecycleOwner.lifecycle,
                    host.walletLocked
                ) { viewModel.isWalletUnlocked }
                    .collect { scanDialog.value = it }
            }
        } else if (viewModel.scanOutcome.value.isDialog) {
            viewModel.resetScanOutcome()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val lockState = host?.walletLocked ?: kotlinx.coroutines.flow.MutableStateFlow(true)
                combine(viewModel.uiState, lockState) { state, locked -> state to locked }.collect { (state, locked) ->
                    if (locked || !viewModel.isWalletUnlocked || state.recordsStatus == ConnectionRecordsStatus.UNAVAILABLE ||
                        state.recordsStatus == ConnectionRecordsStatus.NO_IDENTITY) {
                        rowDisconnect?.cancel()
                        listOf(APPROVAL_DIALOG, DETAILS_DIALOG).forEach { tag ->
                            (childFragmentManager.findFragmentByTag(tag) as? androidx.fragment.app.DialogFragment)?.let {
                                it.dialog?.hide()
                                it.dismissAllowingStateLoss()
                            }
                        }
                        return@collect
                    }
                    if (state.recordsStatus == ConnectionRecordsStatus.READY && state.pendingRequest != null &&
                        childFragmentManager.findFragmentByTag(APPROVAL_DIALOG) == null &&
                        !childFragmentManager.isStateSaved) {
                        ApproveConnectionDialog().showNow(childFragmentManager, APPROVAL_DIALOG)
                    }
                    if (state.recordsStatus == ConnectionRecordsStatus.READY && state.selectedConnection != null &&
                        state.pendingRequest == null && childFragmentManager.findFragmentByTag(DETAILS_DIALOG) == null &&
                        !childFragmentManager.isStateSaved) {
                        ConnectionDetailsDialog().showNow(childFragmentManager, DETAILS_DIALOG)
                    }
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val lockState = host?.walletLocked ?: kotlinx.coroutines.flow.MutableStateFlow(true)
                combine(viewModel.callbackOffer, lockState) { callback, locked -> callback to locked }
                    .collectLatest { (callback, locked) ->
                        if (callback != null && !locked && viewModel.isWalletUnlocked) {
                            val uri = Uri.parse(callback)
                            val confirmed = showUnlockedDialog { connectionCallbackDialog(requireContext(), uri.host.orEmpty()) }
                            if (!viewModel.isWalletUnlocked) return@collectLatest
                            if (confirmed == true) {
                                try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                                catch (e: android.content.ActivityNotFoundException) {
                                    Toast.makeText(requireContext(), R.string.dash_connect_return_unavailable, Toast.LENGTH_LONG).show()
                                }
                            }
                            viewModel.resetCallbackOffer()
                        }
                    }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshConnections()
    }

    /** An Active row's Disconnect does what its details sheet's does. */
    private fun disconnectFromRow(connection: DAppConnection) {
        if (rowDisconnect?.isActive == true) return
        rowDisconnect = launchConnectionDisconnect(viewModel, connection)
    }

    private fun openStore() {
        val opened = listOf(Constants.MARKET_APP_URL, Constants.WEBMARKET_APP_URL).any { url ->
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.format(requireContext().packageName))))
                true
            } catch (e: android.content.ActivityNotFoundException) {
                false
            }
        }
        if (!opened) Toast.makeText(requireContext(), R.string.dash_connect_update_no_store, Toast.LENGTH_LONG).show()
    }

    internal fun launchScanner() {
        if (!viewModel.isWalletUnlocked || !viewModel.canUseConnections) return
        scanLauncher.launch(ScanActivity.getIntent(requireActivity()))
    }

    private suspend fun showUnlockedDialog(create: () -> org.dash.wallet.common.ui.dialogs.AdaptiveDialog): Boolean? {
        val host = activity as? LockScreenActivity ?: return null
        return awaitUnlockedConnectionDialog(host, viewLifecycleOwner, host.walletLocked,
            { viewModel.isWalletUnlocked }, create)
    }

    override fun onDestroyView() {
        scanDialog.value = null
        viewModel.bindWalletUnlockCheck { false }
        super.onDestroyView()
    }

    companion object {
        private const val APPROVAL_DIALOG = "approve_connection_dialog"
        private const val DETAILS_DIALOG = "connection_details_dialog"
        /** Matches the `scannedUri` argument in nav_home.xml. */
        const val ARG_SCANNED_URI = "scannedUri"
        const val ARG_OPENED_FROM_URL = "openedFromUrl"
    }
}
