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
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.transactions.TransactionResultActivity
import de.schildbach.wallet_test.R
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.LockScreenBroadcaster
import org.dash.wallet.common.ui.LockScreenHost
import org.dash.wallet.common.ui.handleWhenResumed
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.scan.ScanActivity
import javax.inject.Inject

/**
 * The Advanced-mode external send flow (MO-1121), a `nav_home` destination without the bottom
 * navigation. Its argument [ExternalSendViewModel.ARG_PREFILL] is an already-validated scanned
 * destination; without it the flow starts on the empty address page.
 *
 * Confirm captures the exact request, then asks for PIN/biometric, then hands it to the
 * app-scoped [ExternalSendExecutor]: leaving the screen does not cancel the send.
 */
@AndroidEntryPoint
class ExternalSendFragment : Fragment() {

    private val viewModel by viewModels<ExternalSendViewModel>()

    @Inject
    lateinit var authManager: AuthenticationManager

    @Inject
    lateinit var lockScreenBroadcaster: LockScreenBroadcaster

    @Inject
    lateinit var config: Configuration

    @Inject
    lateinit var contactPayeeLookup: ContactPayeeLookup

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
                // A Core link naming a contact who wrote to us: the contact payment flow.
                if (contactPayeeLookup.takesContactFlow(input)) {
                    openPaymentRequest(input)
                } else {
                    handleScan(input)
                }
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
                            onMaxClick = viewModel::onMaxClick,
                            onShowSourceSheet = viewModel::onShowSourceSheet,
                            onDismissSourceSheet = viewModel::onDismissSourceSheet,
                            onSourceSelected = viewModel::onSourceSelected,
                            onRetryIdentity = viewModel::onRetryIdentity,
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
        // A prefilled `user=` link is paid here only after the contact check: a contact who
        // wrote to us, or a check that could not be read, takes the contact flow instead.
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.uiState.map { it.contactCheckPending }.distinctUntilChanged().collect { pending ->
                if (pending == null) return@collect
                val takesContactFlow = contactPayeeLookup.takesContactFlow(pending)
                viewModel.onContactCheck(pending, takesContactFlow)
                if (takesContactFlow) openPaymentRequest(pending)
            }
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
            showTransactionResult(txId)
            return
        }
        val status = state.status
        if (status is ExternalSendStatus.Done) {
            onResultClosed(status.result)
            return
        }
        if (!viewModel.onBack()) leave()
    }

    private fun leave() {
        val navController = findNavController()
        // A second tap while the pop runs would pop the payments screen too.
        if (navController.currentDestination?.id == R.id.externalSendFragment) {
            navController.popBackStack()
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

    /** Continue on the address page; a payment request opens the older Send screen. */
    /**
     * Continue on the address page. A Core link naming a contact who wrote to us
     * ([ContactPayeeLookup]) and a payment request the older Send screen owns open it there.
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
        viewLifecycleOwner.lifecycleScope.launch {
            val takesContactFlow = contactPayeeLookup.takesContactFlow(input)
            // The answer is for [input]: if the user replaced the address (or left the page)
            // while it was read, it says nothing about what is there now.
            val now = viewModel.uiState.value
            if (now.addressInput.trim() != input || now.step != ExternalSendStep.ADDRESS) return@launch
            if (takesContactFlow) {
                openPaymentRequest(input)
                return@launch
            }
            val request = viewModel.onAddressContinue() ?: return@launch
            openPaymentRequest(request)
        }
    }

    /** Connections validates and approves a DashConnect link. */
    private fun openConnections(link: String) {
        val navController = findNavController()
        if (navController.currentDestination?.getAction(R.id.externalSend_to_connections) != null) {
            navController.navigate(ExternalSendFragmentDirections.externalSendToConnections(link))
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
            Constants.SUPPORTS_CONNECT,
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
        val pinOnly = externalSendRequiresPin(request.amount, config.biometricLimit)
        viewLifecycleOwner.lifecycleScope.launch {
            val activity = activity ?: return@launch
            if (authManager.authenticate(activity, pinOnly) == null) return@launch
            viewModel.submit(request)
        }
    }

    /**
     * A terminal outcome (sent, or may have gone through — including the one shown after a
     * process restart) returns Home, the way a completed send does elsewhere. NotSent stays
     * on this screen so the user can try again.
     */
    private fun onResultClosed(result: ExternalSendResult) {
        viewModel.onResultAcknowledged()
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
        startActivity(TransactionResultActivity.createIntent(requireActivity(), Sha256Hash.wrap(txId), false))
        viewModel.onResultAcknowledged()
        leaveToHome()
    }

    /**
     * Pops back to Home (the bottom navigation follows the destination change). Falls back
     * to [leave] when Home is not on the back stack so the user is never stranded here.
     */
    private fun leaveToHome() {
        val navController = findNavController()
        // A second tap while the pop runs would act on the screen below.
        if (navController.currentDestination?.id == R.id.externalSendFragment) {
            if (!navController.popBackStack(R.id.walletFragment, false)) {
                navController.popBackStack()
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
