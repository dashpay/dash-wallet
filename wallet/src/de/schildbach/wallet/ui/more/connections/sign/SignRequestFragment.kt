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

package de.schildbach.wallet.ui.more.connections.sign

import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.dimensionResource
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.more.connections.ConnectAuthenticator
import de.schildbach.wallet.ui.more.connections.ConnectRequestGate
import de.schildbach.wallet.ui.more.connections.awaitUnlockedConnectionDialog
import de.schildbach.wallet.ui.more.connections.connectionCallbackDialog
import de.schildbach.wallet.ui.more.connections.protocol.DashPaySignUri
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.DialogComposeContainerBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.dialogs.OffsetDialogFragment
import javax.inject.Inject

/**
 * Opens [input] in the sign screen when it is a `dashpay://sign` request, unless another request is open,
 * whose sheet then says so. False for any other code, which the caller handles as before.
 */
fun NavController.openSignRequest(input: String, openedFromUrl: Boolean = false): Boolean {
    if (!DashPaySignUri.isSignUri(input.trim())) return false
    if (!ConnectRequestGate.admits()) return true
    navigate(
        R.id.signRequestFragment,
        bundleOf(SignRequestViewModel.ARG_URI to input, SignRequestViewModel.ARG_OPENED_FROM_URL to openedFromUrl)
    )
    return true
}

/** Owns a `dashpay://sign` request and shows it in [SignRequestDialog] while the wallet is unlocked. */
@AndroidEntryPoint
class SignRequestFragment : Fragment() {
    @Inject
    lateinit var authManager: AuthenticationManager

    @Inject
    lateinit var config: Configuration
    private val authenticator by lazy { ConnectAuthenticator(authManager, config) }
    private val viewModel: SignRequestViewModel by viewModels()
    private var approval: Job? = null

    private val host: LockScreenActivity? get() = activity as? LockScreenActivity
    private val isUnlocked: Boolean
        get() = host?.let { !it.walletLocked.value && !it.lockScreenDisplayed } == true

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FrameLayout(requireContext()).apply { setBackgroundResource(R.color.background_primary) }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val host = host ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(viewModel.uiState, host.walletLocked) { state, _ -> state }.collect { state ->
                    if (!isUnlocked) {
                        dialog()?.dismissAllowingStateLoss()
                        return@collect
                    }
                    viewModel.start()
                    when {
                        state.isClosed -> close()
                        state.declinedReturnUrl != null -> {
                            approval?.cancel()
                            dialog()?.dismissAllowingStateLoss()
                        }
                        dialog() == null && !childFragmentManager.isStateSaved ->
                            SignRequestDialog().showNow(childFragmentManager, DIALOG)
                    }
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                // The sheet says it while it is there; the question about returning has no room for it.
                combine(viewModel.uiState, ConnectRequestGate.refused) { state, refused ->
                    refused && state.declinedReturnUrl != null
                }.collect { isUnsaid ->
                    if (isUnsaid && isUnlocked) {
                        Toast.makeText(requireContext(), R.string.dash_connect_another_request, Toast.LENGTH_LONG).show()
                        ConnectRequestGate.onRefusalShown()
                    }
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(viewModel.uiState, host.walletLocked) { state, locked ->
                    state.declinedReturnUrl?.takeUnless { locked }
                }.distinctUntilChanged().collectLatest { url ->
                    if (url != null && isUnlocked) askToReturn(host, url)
                }
            }
        }
    }

    /** As after a declined `connect` request: the address opens only when the user confirms its host. */
    private suspend fun askToReturn(host: LockScreenActivity, url: String) {
        val confirmed = awaitUnlockedConnectionDialog(host, viewLifecycleOwner, host.walletLocked, { isUnlocked }) {
            connectionCallbackDialog(requireContext(), Uri.parse(url).host.orEmpty())
        }
        if (!isUnlocked) return
        if (confirmed == true) open(url)
        viewModel.onReturnPromptClosed()
    }

    internal fun approve() {
        if (!isUnlocked || approval?.isActive == true && viewModel.uiState.value.isWorking) return
        // A dismissed biometric error never answers, so a new tap replaces the previous prompt.
        approval?.cancel()
        approval = viewLifecycleOwner.lifecycleScope.launch {
            val needed = viewModel.approval() ?: return@launch
            if (!authenticator.authenticate(requireActivity(), needed.amount, needed.needsPin)) return@launch
            // What was authenticated is what is approved: the sheet can change behind the prompt.
            if (viewModel.approval() == needed) viewModel.approve { isUnlocked }
        }
    }

    internal fun returnToApp() {
        viewModel.returnUrl()?.let(::open)
        close()
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.dash_connect_return_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun close() {
        dialog()?.dismissAllowingStateLoss()
        val navController = findNavController()
        if (navController.currentDestination?.id == R.id.signRequestFragment) navController.popBackStack()
    }

    private fun dialog() = childFragmentManager.findFragmentByTag(DIALOG) as? SignRequestDialog

    private companion object {
        const val DIALOG = "sign_request_dialog"
    }
}

/** The approval sheet; [SignRequestFragment] owns the request. */
class SignRequestDialog : OffsetDialogFragment(R.layout.dialog_compose_container) {
    override val backgroundStyle = R.style.SecondaryBackground
    override val forceExpand = true
    private val viewModel: SignRequestViewModel by viewModels({ requireParentFragment() })
    private val owner get() = parentFragment as? SignRequestFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = viewModel.uiState.value.canClose
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val closeButton = view.findViewById<View>(org.dash.wallet.common.R.id.collapse_button)
        closeButton?.setOnClickListener { viewModel.dismiss() }
        DialogComposeContainerBinding.bind(view).composeContainer.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val state by viewModel.uiState.collectAsState()
                val anotherArrived by ConnectRequestGate.refused.collectAsState()
                LaunchedEffect(state.canClose) {
                    isCancelable = state.canClose
                    closeButton?.isEnabled = state.canClose
                }
                val actions = remember {
                    SignSheetActions(
                        onSeen = viewModel::onRequestSeen,
                        onApprove = { owner?.approve() },
                        onDeny = viewModel::dismiss,
                        onRetry = viewModel::retry,
                        onReturn = { owner?.returnToApp() },
                        onSwitchIdentity = viewModel::switchIdentity,
                        onSelectSource = viewModel::selectSource,
                        onNoticeShown = ConnectRequestGate::onRefusalShown,
                        onClose = viewModel::dismiss
                    )
                }
                DashWalletTheme {
                    // The expanded sheet is full height but offset by the top margin, so only the
                    // rest is visible; cap the content there to keep the buttons on screen.
                    val marginTop = dimensionResource(org.dash.wallet.common.R.dimen.offset_dialog_margin_top)
                    BoxWithConstraints(Modifier.navigationBarsPadding()) {
                        SignRequestSheet(
                            state,
                            actions,
                            Modifier.heightIn(max = maxHeight - marginTop),
                            anotherArrived
                        )
                    }
                }
            }
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        viewModel.dismiss()
        super.onCancel(dialog)
    }
}
