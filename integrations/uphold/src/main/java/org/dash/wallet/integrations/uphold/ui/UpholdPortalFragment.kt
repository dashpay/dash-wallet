/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.integrations.uphold.ui

import android.animation.ObjectAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.dash.wallet.common.databinding.FragmentIntegrationPortalBinding
import org.dash.wallet.common.services.ReceiveAddressUnavailableException
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.blinkAnimator
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.setAmount
import org.dash.wallet.common.ui.setFormat
import org.dash.wallet.common.ui.setRoundedBackground
import org.dash.wallet.common.ui.toastIfStillAttached
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.openCustomTab
import org.dash.wallet.common.util.toFormattedString
import org.dash.wallet.integrations.uphold.R
import org.dash.wallet.integrations.uphold.data.RequirementsCheckResult
import org.dash.wallet.integrations.uphold.data.UpholdConstants

@AndroidEntryPoint
class UpholdPortalFragment : Fragment(R.layout.fragment_integration_portal) {
    companion object {
        const val AUTH_RESULT_ACTION = "UpholdPortalFragment.AUTH_RESULT"
        const val INTENT_ACTION = "action"
        const val LOGIN_AND_CLOSE = "login_and_close"
    }

    private val binding by viewBinding(FragmentIntegrationPortalBinding::bind)
    private val viewModel by viewModels<UpholdViewModel>()
    private var balanceAnimator: ObjectAnimator? = null
    private var action: String? = null

    // A Transfer tap is resolving the login: the button stays off until it is done,
    // whatever state updates arrive meanwhile.
    private var transferPending = false

    private val authResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val uri = intent.extras?.get("uri") as Uri?
            val code = uri?.getQueryParameter("code")
            val state = uri?.getQueryParameter("state")

            if (code != null && state != null) {
                lifecycleScope.launch {
                    AdaptiveDialog.withProgress(getString(R.string.loading), requireActivity()) {
                        viewModel.onAuthResult(code, state)
                    }
                }
            }

            startActivity(intent)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        println(requireArguments())
        action = requireArguments().getString(INTENT_ACTION)

        binding.balanceDash.setFormat(viewModel.balanceFormat)
        binding.balanceDash.setApplyMarkup(false)

        binding.toolbarTitle.text = getString(R.string.uphold_account)
        binding.toolbarIcon.setImageResource(R.drawable.ic_uphold)
        binding.disconnectedIndicator.isVisible = false
        binding.balanceHeader.text = getString(R.string.uphold_account_dash_balance)
        binding.additionalInfo.isVisible = true
        binding.additionalInfoIcon.setImageResource(R.drawable.logo_topper)
        binding.additionalInfoTxt.text = getString(R.string.uphold_powered_by)
        binding.convertBtn.isVisible = false
        binding.transferSubtitle.text = getString(R.string.uphold_transfer_to_this_wallet)
        binding.disconnectTitle.text = getString(R.string.uphold_disconnect)
        binding.linkAccountBtn.text = getString(R.string.uphold_link_account)
        binding.additionalInfo.setRoundedBackground(R.style.UpholdTextHighlight)

        setConnectedState(viewModel.uiState.value.isUserLoggedIn)

        binding.toolbar.setOnClickListener {
            findNavController().popBackStack()
        }

        binding.buyBtn.setOnClickListener {
            // The VIEW's scope, as in BuyAndSellIntegrationsFragment: this
            // fragment stays on the back stack behind the screens it navigates
            // to, so a fragment-scoped coroutine would still be active and
            // attached when the parked read unwinds and would toast over them.
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val uri = viewModel.topperBuyUrl(getString(R.string.dash_wallet_name))
                    viewModel.logEvent(AnalyticsConstants.Topper.ENTER_UPHOLD)
                    requireActivity().openCustomTab(uri)
                } catch (ex: ReceiveAddressUnavailableException) {
                    // See BuyAndSellIntegrationsFragment: no safe deposit address.
                    // Guarded — the read parks uncancellably, so this can run once
                    // the fragment is gone and `requireContext()` would throw.
                    toastIfStillAttached(org.dash.wallet.common.R.string.loading_error)
                }
            }
        }
        binding.transferBtn.setOnClickListener {
            // The connected state shown may still come from the check that only
            // sees a token is stored: resolve it before opening the transfer.
            // The button stays disabled meanwhile (setConnectedState keeps it so),
            // so repeated taps cannot queue more than one transfer screen.
            if (transferPending) {
                return@setOnClickListener
            }
            transferPending = true
            binding.transferBtn.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                val isUserLoggedIn = try {
                    viewModel.resolveLogin()
                } finally {
                    transferPending = false
                }
                setConnectedState(isUserLoggedIn)
                // The resolve may end after the user left the portal or the lock screen
                // came up: then open nothing (the user taps again) rather than wait and
                // act on a result that may be stale by then.
                if (isUserLoggedIn && !viewModel.uiState.value.balance.isZero && canLaunchNow()) {
                    viewModel.logEvent(AnalyticsConstants.Uphold.TRANSFER_DASH)
                    openWithdrawals()
                }
            }
        }
        binding.linkAccountBtn.setOnClickListener {
            viewModel.logEvent(AnalyticsConstants.Uphold.BUY_DASH)
            linkAccount()
        }

        binding.disconnectBtn.setOnClickListener { confirmLogout() }
        binding.root.setOnRefreshListener {
            lifecycleScope.launch {
                viewModel.refreshBalance()
            }
        }
        this.balanceAnimator = binding.balanceHeader.blinkAnimator

        // Until the encrypted prefs load, isUserLoggedIn may come from the check
        // that only sees a token is stored (a token that cannot be decrypted
        // counts). Resolve it before observing and before the first decisions:
        // closing for LOGIN_AND_CLOSE, refreshing or linking cannot be undone
        // by a later correction. Once the prefs are warm this is immediate.
        // Link stays off until then too: with LOGIN_AND_CLOSE a tap meanwhile and
        // the automatic link below would open two login tabs.
        binding.linkAccountBtn.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val isUserLoggedIn = viewModel.resolveLogin()
            // Not a logout the user saw happen: no "not logged in" dialog.
            setConnectedState(isUserLoggedIn)
            binding.linkAccountBtn.isEnabled = true

            viewModel.uiState.observe(viewLifecycleOwner) { uiState ->
                binding.balanceDash.setAmount(uiState.balance)
                uiState.fiatBalance?.let {
                    binding.balanceLocal.text = it.toFormattedString()
                }

                if (uiState.isUserLoggedIn) {
                    setConnectedState(true)
                    if (action == LOGIN_AND_CLOSE) {
                        action = null
                        findNavController().popBackStack()
                    }
                } else if (binding.connectedGroup.isVisible) {
                    // The screen thinks it's still connected. Show the dialog and change the state.
                    showNotLoggedInDialog()
                }

                if (uiState.isBalanceUpdating) {
                    balanceAnimator?.start()
                } else {
                    binding.root.isRefreshing = false
                    balanceAnimator?.end()
                }

                uiState.errorCode?.let {
                    showErrorAlert(it)
                }
            }

            if (isUserLoggedIn) {
                lifecycleScope.launch {
                    viewModel.refreshBalance()
                    viewModel.checkCapabilities()
                }
            } else if (action == LOGIN_AND_CLOSE && canLaunchNow()) {
                // Only while the portal is in front and unlocked: opening the browser
                // turns off the auto-lock timer. Otherwise the Link button is shown.
                // TODO: what event should be logged here?
                linkAccount()
            }
        }

        LocalBroadcastManager.getInstance(requireContext()).registerReceiver(
            authResultReceiver,
            IntentFilter(AUTH_RESULT_ACTION)
        )
    }

    private fun showErrorAlert(code: Int) {
        var messageId = R.string.loading_error

        if (code == 400 || code == 408 || code >= 500) messageId = R.string.uphold_error_not_available
        if (code == 403 || code >= 400) messageId = R.string.uphold_error_report_issue

        AdaptiveDialog.create(
            R.drawable.ic_error,
            getString(R.string.uphold_error),
            getString(messageId),
            getString(android.R.string.ok)
        ).show(requireActivity()) {
            viewModel.errorHandled()
        }
    }

    private fun openWithdrawals() {
        UpholdWithdrawalHelper.requirementsSatisfied(requireActivity()) { result ->
            if (result === RequirementsCheckResult.Satisfied) {
                openTransferActivity()
            } else if (result === RequirementsCheckResult.Resolve) {
                requireActivity().openCustomTab(UpholdConstants.PROFILE_URL)
            }
        }
    }

    private fun openTransferActivity() {
        val intent = Intent(requireContext(), UpholdTransferActivity::class.java)
        intent.putExtra(UpholdTransferActivity.EXTRA_TITLE, getString(R.string.uphold_account))
        intent.putExtra(UpholdTransferActivity.EXTRA_MESSAGE, getString(R.string.uphold_withdrawal_instructions))
        intent.putExtra(UpholdTransferActivity.EXTRA_MAX_AMOUNT, viewModel.uiState.value.balance.duffs)
        startActivity(intent)
    }

    private fun confirmLogout() {
        lifecycleScope.launch {
            val logout = AdaptiveDialog.custom(R.layout.uphold_logout_confirm).showAsync(requireActivity())

            if (logout == true) {
                setConnectedState(false)
                viewModel.revokeUpholdAccessToken()
                requireActivity().openCustomTab(UpholdConstants.LOGOUT_URL)
            }
        }
    }

    private fun showNotLoggedInDialog() {
        val dialog = AdaptiveDialog.create(
            R.drawable.ic_error,
            getString(R.string.uphold_error),
            getString(R.string.uphold_error_not_logged_in),
            getString(R.string.button_dismiss),
            ""
        )
        dialog.isCancelable = false
        dialog.show(requireActivity()) {
            setConnectedState(false)
        }
    }

    private fun linkAccount() {
        val url = viewModel.getLinkAccountUrl()
        viewModel.logEvent(AnalyticsConstants.Uphold.LINK_ACCOUNT)
        requireActivity().openCustomTab(url)
    }

    /**
     * The portal is in front and the lock screen is not up, so a launch that waited on the
     * login check may run. The lock screen covers a resumed screen without pausing it.
     */
    private fun canLaunchNow(): Boolean =
        viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            (activity as? LockScreenHost)?.lockScreenDisplayed != true

    private fun setConnectedState(isConnected: Boolean) {
        binding.connectedGroup.isVisible = isConnected
        binding.linkAccountBtn.isVisible = !isConnected
        binding.additionalInfo.isVisible = !isConnected
        binding.transferBtn.isEnabled = isConnected && !transferPending
        binding.transferIcon.setRoundedBackground(
            if (isConnected) {
                R.style.TransferDashCircle
            } else {
                R.style.DisabledCircle
            }
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        LocalBroadcastManager.getInstance(requireContext()).unregisterReceiver(authResultReceiver)
    }

    override fun onDestroy() {
        super.onDestroy()
        this.balanceAnimator = null
    }
}
