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

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.fragment.findNavController
import androidx.navigation.navOptions
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.ui.main.MainActivity
import de.schildbach.wallet.ui.more.connections.ConnectAvailability
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.transactions.TransactionResultActivity
import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.LockScreenBroadcaster
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.handleWhenResumed
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.scan.ScanActivity
import javax.inject.Inject

/**
 * The Advanced-mode external send flow (MO-1121), a `nav_home` destination without the bottom
 * navigation. Its argument [ExternalSendViewModel.ARG_PREFILL] is an already-validated scanned
 * destination; without it the flow starts on the empty address page. The quick scan opens it
 * on its own in [QuickSendActivity] (`nav_quick_send`), where it is the only screen.
 *
 * Confirm captures the exact request, then asks for PIN/biometric, then hands it to the
 * app-scoped [ExternalSendExecutor]: leaving the screen does not cancel the send.
 */
@AndroidEntryPoint
class ExternalSendFragment : Fragment() {

    companion object {
        /**
         * This screen's arguments to pay the DashPay contact [contactUserId] from Core, at their
         * contact address ([ExternalSendViewModel.ARG_CONTACT_USER_ID]): every Core payment to a
         * contact (profile sheet, contacts, Send to username) opens it with these. [username]
         * names a contact whose profile is not cached yet ([ExternalSendViewModel.ARG_CONTACT_USERNAME]).
         */
        fun contactArgs(contactUserId: String, username: String?): Bundle =
            bundleOf(
                ExternalSendViewModel.ARG_CONTACT_USER_ID to contactUserId,
                ExternalSendViewModel.ARG_CONTACT_USERNAME to username
            )

        /**
         * Opens this screen over [navController]'s current page to pay the contact [contactUserId]
         * ([username]) on Core, from a `nav_home` screen (MainActivity), with the slide the actions to it use.
         * Back returns to that page. Does nothing while this screen is already on top, so a
         * repeated result cannot stack a second one.
         */
        fun payContact(navController: NavController, contactUserId: String, username: String?) {
            if (navController.currentDestination?.id == R.id.externalSendFragment) return
            navController.navigate(
                R.id.externalSendFragment,
                contactArgs(contactUserId, username),
                navOptions {
                    anim {
                        enter = R.anim.slide_in_right
                        exit = R.anim.activity_stay
                        popExit = R.anim.slide_out_left
                    }
                }
            )
        }
    }

    private val viewModel by viewModels<ExternalSendViewModel>()

    @Inject
    lateinit var authManager: AuthenticationManager

    @Inject
    lateinit var lockScreenBroadcaster: LockScreenBroadcaster

    @Inject
    lateinit var config: Configuration

    @Inject
    lateinit var analytics: AnalyticsService

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val input = result.data?.getStringExtra(ScanActivity.INTENT_EXTRA_RESULT)
        if (result.resultCode == Activity.RESULT_OK && input != null) {
            // Held until the mode is read: it decides the scan's route, and the flow takes no
            // input before then.
            viewLifecycleOwner.lifecycleScope.launch {
                viewModel.uiState.first { it.acceptsInput }
                // Only the address page takes a scan. A result that comes back after the flow
                // moved on (a prefill or restore entered the amount step) is dropped: applying
                // it there would change the address field but not the recipient or the amount
                // already shown and saved.
                if (viewModel.uiState.value.step != ExternalSendStep.ADDRESS) return@launch
                handleScan(input)
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                DashWalletTheme {
                    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                    BackHandler { onBack() }
                    // Built once: a new instance per uiState emission (every key press) would
                    // make every child taking it recompose.
                    val actions = remember {
                        ExternalSendActions(
                            onBack = ::onBack,
                            onAddressChanged = viewModel::onAddressChanged,
                            onScanClick = ::scan,
                            onShowClipboard = ::showClipboard,
                            onClipboardEntrySelected = viewModel::onClipboardEntrySelected,
                            onAddressContinue = ::continueFromAddress,
                            onKeyInput = viewModel::onKeyInput,
                            onCurrencySelected = viewModel::onCurrencySelected,
                            onMaxClick = { withAuthentication(keepSource = true, then = viewModel::onMaxClick) },
                            onRevealBalance = { withAuthentication {} },
                            onShowSourceSheet = viewModel::onShowSourceSheet,
                            onDismissSourceSheet = viewModel::onDismissSourceSheet,
                            onSourceSelected = viewModel::onSourceSelected,
                            onRetryIdentity = viewModel::onRetryIdentity,
                            onRetryPayee = viewModel::onRetryPayee,
                            onAmountContinue = viewModel::onAmountContinue,
                            onDismissConfirm = viewModel::onDismissConfirm,
                            onConfirm = ::authenticateAndSend,
                            onLeave = ::leave,
                            onResultClosed = ::onResultClosed
                        )
                    }
                    ExternalSendScreen(uiState = uiState, actions = actions)
                }
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // A sent outcome with its txid opens the transaction result screen, once, and only while
        // this screen is resumed and the wallet unlocked (nothing over the PIN screen). The
        // executor keeps the outcome until it is acknowledged, so a screen recreated or returned
        // to meanwhile opens it then. Opening acknowledges it in the same turn.
        handleWhenResumed(
            viewModel.openTransactionResult,
            lockScreenBroadcaster.unlocked,
            viewModel::takeTransactionResult,
            putBack = {}
        ) { txId ->
            showTransactionResult(txId)
            true
        }
    }

    /**
     * Back is ignored while the lock screen covers this screen: the activity's own callback,
     * which ignores it too, runs only after this one. While the outcome shows, Back acknowledges
     * it, as the dialog it replaced did on dismiss-on-back.
     */
    private fun onBack() {
        if ((activity as? LockScreenHost)?.lockScreenDisplayed == true) return
        val state = viewModel.uiState.value
        val txId = state.openTransactionResult
        if (txId != null) {
            // Acknowledges the outcome: in the quick send only once the user authenticated.
            withAuthentication { if (viewModel.takeTransactionResult(txId)) showTransactionResult(txId) }
            return
        }
        val status = state.status
        if (status is ExternalSendStatus.Done) {
            onResultClosed(status.result)
            return
        }
        if (!viewModel.onBack()) leave()
    }

    /**
     * Back out of this screen. In the quick send ([QuickSendActivity]) it is the only screen,
     * so its activity finishes instead: a pop would leave an empty screen.
     */
    private fun leave() {
        val navController = findNavController()
        // A second tap while the pop runs would pop the payments screen too.
        if (navController.currentDestination?.id == R.id.externalSendFragment) {
            if (navController.previousBackStackEntry == null) {
                activity?.finish()
            } else {
                navController.popBackStack()
            }
        }
    }

    private fun scan() {
        // The scan icon is disabled until then too; this guards a tap that raced the change.
        val state = viewModel.uiState.value
        if (!state.acceptsInput || state.step != ExternalSendStep.ADDRESS) return
        scanLauncher.launch(ScanActivity.getIntent(activity))
    }

    /**
     * The clipboard is read only here, on the user's tap; its text is never logged. Only an
     * item's own text is read: `coerceToText` would open a URI-only item through another
     * app's content provider on the main thread, and an address is never one.
     */
    private fun showClipboard() {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = clipboard?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).text?.toString()
        } else {
            null
        }
        viewModel.onClipboardRead(text)
    }

    /**
     * Continue on the address page: a destination (a Core link naming a DashPay user included,
     * see [PayeeLookup]) continues here; a payment request the older Send screen owns opens it.
     */
    private fun continueFromAddress() {
        val state = viewModel.uiState.value
        if (!state.canContinueAddress) return
        val input = state.addressInput.trim()
        // A pasted DashConnect link opens Connections, as a scanned one does.
        if (state.addressIsConnectLink) {
            openConnections(input)
            return
        }
        val request = viewModel.onAddressContinue() ?: return
        openPaymentRequest(request)
    }

    /** Connections validates and approves a DashConnect link. */
    private fun openConnections(link: String) {
        val navController = findNavController()
        if (navController.currentDestination?.getAction(R.id.externalSend_to_connections) != null) {
            navController.navigate(ExternalSendFragmentDirections.externalSendToConnections(link))
        } else {
            // The quick send (QuickSendActivity) has no Connections screen: open it in
            // the main screen, whose lock screen asks for the PIN first.
            startActivity(MainActivity.createDashConnectIntent(requireContext(), link))
        }
    }

    /** A payment request the older Send screen owns: opened there, its parse error shown here. */
    private fun openPaymentRequest(input: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val error = openScannedPaymentRequest(requireContext(), input, source = "") ?: return@launch
            val activity = activity ?: return@launch
            AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.error),
                error,
                getString(R.string.button_dismiss)
            ).show(activity)
        }
    }

    /**
     * A scanned code, classified as the Send tab does ([AdvancedSendViewModel.scanActionFor]):
     * a DashConnect code opens Connections, a payment request (BIP70/AnyPay, a DashPay
     * contact's QR, …) its own flow, as the older "Send to address" screen did, and in Basic
     * mode an identity ID the contact payment flow; a destination, or anything unusable, goes
     * into the address field, which validates it and says why.
     */
    private fun handleScan(input: String) {
        val action = AdvancedSendViewModel.scanActionFor(
            input,
            AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id),
            ConnectAvailability.isEnabled,
            DashConnectUri::isConnectUri,
            viewModel.uiState.value.advancedMode == true
        )
        when (action) {
            is AdvancedScanAction.DashConnect -> openConnections(action.input)
            is AdvancedScanAction.PaymentRequest -> openPaymentRequest(action.input)
            is AdvancedScanAction.PayToUser -> openContactPayment(requireContext(), action.userId, source = "")
            is AdvancedScanAction.ExternalSend, is AdvancedScanAction.Error -> viewModel.onAddressChanged(input)
        }
    }

    /**
     * Capture what the confirm sheet shows BEFORE authenticating (the
     * `captureAuthenticateAndSubmit` contract of the shielded flows), then send exactly that.
     * A failed or cancelled authentication sends nothing. At or above the Settings biometric
     * limit only the PIN authenticates ([externalSendRequiresPin]), as on the Send screen.
     */
    private fun authenticateAndSend() {
        val request = viewModel.confirmedRequest() ?: return
        // The amount was entered with the balances hidden: its funds are checked only now.
        val fundsUnchecked = viewModel.uiState.value.balanceHidden
        val pinOnly = externalSendRequiresPin(request.amount, config.biometricLimit)
        viewLifecycleOwner.lifecycleScope.launch {
            val activity = activity ?: return@launch
            if (authManager.authenticate(activity, pinOnly) == null) return@launch
            // Authenticated: in the quick send the balances and this send's outcome may show.
            viewModel.onBalanceRevealed()
            if (fundsUnchecked && !viewModel.coversConfirmedAmount(request)) return@launch
            // Counted when the send is accepted, as the older Send screen's handleGo does.
            if (viewModel.submit(request)) logQuickSend(AnalyticsConstants.LockScreen.SCAN_TO_SEND_SEND)
        }
    }

    /**
     * A terminal outcome (sent, or may have gone through — including the one shown after a
     * process restart) returns Home, the way a completed send does elsewhere. NotSent stays
     * on this screen so the user can try again.
     */
    private fun onResultClosed(result: ExternalSendResult) = withAuthentication {
        // The outcome may have changed while the PIN was asked: acknowledge only this one.
        if ((viewModel.uiState.value.status as? ExternalSendStatus.Done)?.result == result) {
            acknowledgeResult(result)
        }
    }

    private fun acknowledgeResult(result: ExternalSendResult) {
        viewModel.onResultAcknowledged()
        if (result is ExternalSendResult.Sent) logQuickSend(AnalyticsConstants.LockScreen.SCAN_TO_SEND_SUCCESS)
        if (result !is ExternalSendResult.NotSent) {
            leaveToHome()
        }
    }

    /**
     * Opens the transaction result screen for [txId] (as [de.schildbach.wallet.ui.send.SendCoinsFragment]
     * does after a send), acknowledges the outcome and returns Home. Called on the main thread
     * with [txId] the current [ExternalSendUIState.openTransactionResult]; acknowledging clears
     * it before anything else can run, so it is opened once.
     */
    private fun showTransactionResult(txId: String) {
        if (!isAdded) return
        // A payment to a DashPay user offers their profile when the result is closed, as the
        // older Send screen does (TransactionResultActivity → DashPayUserBottomSheet).
        startActivity(
            TransactionResultActivity.createIntent(
                requireActivity(),
                Sha256Hash.wrap(txId),
                false,
                viewModel.uiState.value.resultPayee
            )
        )
        viewModel.onResultAcknowledged()
        logQuickSend(AnalyticsConstants.LockScreen.SCAN_TO_SEND_SUCCESS)
        leaveToHome()
    }

    /**
     * Runs [then] once the user may see the wallet's state: at once, except in the quick send
     * before the user authenticated ([ExternalSendUIState.balanceHidden]), where the PIN or
     * biometric is asked first. So, as the older Send screen did there, revealing the balance
     * and Max ask for it; and closing or opening an outcome, which may be an earlier send's
     * "may have gone through" warning after a restart, cannot clear it from a locked phone. A
     * failed or cancelled authentication does nothing. [keepSource]: the authentication is for
     * an action on the source shown, which revealing the balances must not replace
     * ([ExternalSendViewModel.onBalanceRevealed]).
     */
    private fun withAuthentication(keepSource: Boolean = false, then: () -> Unit) {
        if (!viewModel.uiState.value.balanceHidden) {
            then()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val activity = activity ?: return@launch
            if (authManager.authenticate(activity, false) == null) return@launch
            viewModel.onBalanceRevealed(keepSource)
            then()
        }
    }

    /**
     * The lock screen's Scan to Send events, which the older Send screen logged there
     * (`SendCoinsViewModel.logSend` / `logSendSuccess`): only in the quick send.
     */
    private fun logQuickSend(event: String) {
        if (activity is QuickSendActivity) analytics.logEvent(event, mapOf())
    }

    /**
     * Pops back to Home (the bottom navigation follows the destination change). Falls back
     * to [leave] when Home is not on the back stack (the quick send has none), so the user is
     * never stranded here.
     */
    private fun leaveToHome() {
        val navController = findNavController()
        // A second tap while the pop runs would act on the screen below.
        if (navController.currentDestination?.id == R.id.externalSendFragment) {
            if (!navController.popBackStack(R.id.walletFragment, false)) {
                leave()
            }
        }
    }
}

/**
 * Whether authenticating an external send of [amount] must use the PIN: at or above the
 * Settings biometric limit ([biometricLimit], in DASH as [Configuration.getBiometricLimit]
 * stores it), as the Send screen (`SendCoinsViewModel.allowBiometric`) and the payment-request
 * screen require. A limit that does not parse requires the PIN.
 */
internal fun externalSendRequiresPin(amount: Dash, biometricLimit: Float): Boolean {
    val limit = try {
        Dash.parse(biometricLimit.toString())
    } catch (e: IllegalArgumentException) {
        return true
    } catch (e: ArithmeticException) {
        return true
    }
    return !amount.isLessThan(limit)
}
