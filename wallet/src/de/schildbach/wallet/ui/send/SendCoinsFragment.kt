/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.ui.send

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.navArgs
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.Constants
import de.schildbach.wallet.integration.android.BitcoinIntegration
import de.schildbach.wallet.ui.dashpay.DashPayViewModel
import de.schildbach.wallet.ui.CheckPinDialog
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.transactions.TransactionResultActivity
import de.schildbach.wallet.util.AnrException
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.SendCoinsFragmentBinding
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.bitcoinj.core.Coin
import org.bitcoinj.core.InsufficientMoneyException
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.crypto.KeyCrypterException
import org.bitcoinj.utils.ExchangeRate
import org.dash.wallet.common.money.MonetaryFormat
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.services.LockScreenBroadcaster
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.dialogs.PaymentOutcomeUnknownWarning
import org.dash.wallet.common.ui.enter_amount.EnterAmountFragment
import org.dash.wallet.common.ui.enter_amount.EnterAmountViewModel
import org.dash.wallet.common.ui.OutcomeDelivery
import org.dash.wallet.common.ui.handleWhenResumed
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.toFormattedString
import org.slf4j.LoggerFactory
import javax.inject.Inject
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash
import de.schildbach.wallet.util.toFormattedString

@AndroidEntryPoint
open class SendCoinsFragment: Fragment(R.layout.send_coins_fragment) {
    companion object {
        private val log = LoggerFactory.getLogger(SendCoinsFragment::class.java)
        private const val SEND_COINS_SOUND = "send_coins_broadcast_1"
        private const val STATE_REACHED_WHILE_LOCKED = "send_coins_reached_while_locked"
        private const val STATE_LOCK_COUNT = "send_coins_lock_count"
    }

    protected val binding by viewBinding(SendCoinsFragmentBinding::bind)
    protected val viewModel by activityViewModels<SendCoinsViewModel>()
    protected val enterAmountViewModel by activityViewModels<EnterAmountViewModel>()
    private val dashPayViewModel by activityViewModels<DashPayViewModel>()
    private val args by navArgs<SendCoinsFragmentArgs>()

    @Inject lateinit var authManager: AuthenticationManager
    @Inject lateinit var lockScreenBroadcaster: LockScreenBroadcaster
    protected var enterAmountFragment: EnterAmountFragment? = null
    protected var userAuthorizedDuring: Boolean = false
        get() = field || enterAmountFragment?.didAuthorize == true
        set(value) {
            field = value
            enterAmountFragment?.didAuthorize = value
        }

    private val requirePinForBalance by lazy {
        (requireActivity() as LockScreenActivity).keepUnlocked
    }

    /**
     * Whether a shortfall waits for the PIN ([isShortfallShown]); the balance stays behind the
     * PIN ([requirePinForBalance]) either way. Only ever turned on ([onSessionLocked]): when the
     * screen starts on a locked session ([onStart]), or the session locks while it is open.
     */
    private var reachedWhileLocked = false

    private fun readLockedNow(): Boolean = isLockedForShortfall(
        quickScan = args.isQuickScan,
        autoLogoutEnabled = (activity as? LockScreenActivity)?.configuration?.autoLogoutEnabled ?: true,
        walletLockedNow = (activity as? LockScreenActivity)?.isWalletLockedNow ?: true
    )

    /**
     * The session locked, or this screen was started (again) on a locked one: a shortfall waits
     * for the PIN, and a PIN entered on this screen before that (Send, the balance eye or Max:
     * [userAuthorizedDuring] and [EnterAmountFragment.didAuthorize]) no longer counts.
     */
    private fun onSessionLocked() {
        reachedWhileLocked = true
        userAuthorizedDuring = false
        clearMaxBehindPin()
        // Without a view (not created yet, or destroyed) there is nothing revealed to hide.
        if (view != null) {
            hideBalance()
            updateView()
        }
    }

    /**
     * Calls [onSessionLocked] for each lock of the session, in any activity, from now on while the
     * fragment exists, stopped or not. The locks are counted, so none is missed because the wallet
     * already read locked, was unlocked at once, or reads unlocked after a reset of the timer. Nor
     * is one missed while the fragment was destroyed: a restored one goes on from the saved count.
     */
    private fun observeSessionLocks(savedInstanceState: Bundle?) {
        val lockCount = (requireActivity() as LockScreenActivity).walletApplication.autoLogout.lockCount
        val locksBefore = savedInstanceState?.getLong(STATE_LOCK_COUNT) ?: lockCount.value
        lifecycleScope.launch {
            lockCount.filter { it != locksBefore }.collect { onSessionLocked() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        observeSessionLocks(savedInstanceState)
    }

    /** Takes back the amount Max entered, and closes a confirmation of it, whose total is the balance. */
    private fun clearMaxBehindPin() {
        if (enterAmountFragment?.clearMaxBehindPin() == true) {
            requireActivity().supportFragmentManager.fragments
                .filterIsInstance<ConfirmTransactionDialog>()
                .forEach { it.dismissAllowingStateLoss() }
        }
    }

    /** Hides a balance revealed behind the PIN; the next PIN on this screen allows it again. */
    private fun hideBalance() {
        if (requirePinForBalance && binding.paymentHeader.revealBalance) {
            binding.paymentHeader.triggerRevealBalance()
            viewModel.maxOutputAmount.value?.let { balance ->
                updateBalanceLabel(balance, enterAmountViewModel.selectedExchangeRate.value)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        viewModel.isQuickSend = args.isQuickScan
        // A lock seen before a configuration change stays: never shown again without the PIN.
        // Nor is one seen while there was no view.
        reachedWhileLocked = reachedWhileLocked ||
            savedInstanceState?.getBoolean(STATE_REACHED_WHILE_LOCKED) == true
        binding.titleBar.setNavigationOnClickListener {
            requireActivity().finish()
        }

        lifecycleScope.launch {
            try {
                viewModel.initPaymentIntent(args.paymentIntent)
            } catch (ex: SendException) {
                Toast.makeText(requireContext(), R.string.error_loading_identity, Toast.LENGTH_LONG).show()
            }
            // currentAmount requires viewModel.initPaymentIntent be executed first
            enterAmountViewModel.amount.observe(viewLifecycleOwner) {
                viewModel.setAmount(it.toDashjCoin())
                // Also after Max's PIN, which sets the amount it may already hold: no new dry run
                // then, but a shortfall hidden behind the PIN is shown now.
                updateView()
            }
        }

        if (savedInstanceState == null) {
            val intentAmount = args.paymentIntent.amount
            var dashToFiat = viewModel.isDashToFiatPreferred
            // If an amount is specified (in Dash), then set the active currency to Dash
            // If amount is 0 Dash or not specified, then don't change the active currency
            if (intentAmount != null && !intentAmount.isZero) {
                dashToFiat = true
            }

            val fragment = EnterAmountFragment.newInstance(
                initialAmount = args.paymentIntent.amount,
                dashToFiat = dashToFiat,
                requirePinForMaxButton = requirePinForBalance
            )
            childFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .add(R.id.enter_amount_fragment_placeholder, fragment)
                .commitNow()
            enterAmountFragment = fragment
        } else {
            enterAmountFragment = childFragmentManager.findFragmentById(
                R.id.enter_amount_fragment_placeholder
            ) as EnterAmountFragment
            // The PIN is not saved, so neither is what it uncovered.
            if (!userAuthorizedDuring) clearMaxBehindPin()
        }

        binding.paymentHeader.setTitle(getString(R.string.send_coins_fragment_button_send))
        binding.paymentHeader.setPreposition(getString(R.string.to))
        binding.paymentHeader.setOnShowHideBalanceClicked {
            lifecycleScope.launch { revealOrHideBalance(requirePinForBalance) }
        }

        viewModel.isBlockchainReplaying.observe(viewLifecycleOwner) { updateView() }
        viewModel.dryRunSuccessful.observe(viewLifecycleOwner) { isSuccess ->
            if (!isSuccess && viewModel.shouldAdjustAmount()) {
                val newAmount = viewModel.getAdjustedAmount()
                enterAmountFragment?.setAmount(newAmount.toNeutralCoin())
            } else {
                updateView()
            }
        }
        viewModel.state.observe(viewLifecycleOwner) { updateView() }
        viewModel.address.observe(viewLifecycleOwner) {
            if (viewModel.contactData.value?.dashPayProfile == null) {
                binding.paymentHeader.setSubtitle(it)
            }
        }
        viewModel.maxOutputAmount.observe(viewLifecycleOwner) { balance ->
            enterAmountViewModel.setMaxAmount(balance.toNeutralCoin())
            updateBalanceLabel(balance, enterAmountViewModel.selectedExchangeRate.value)
        }

        viewModel.contactData.observe(viewLifecycleOwner) { contactData ->
            contactData?.dashPayProfile?.let { profile ->
                binding.paymentHeader.setSubtitle(profile.displayName.ifEmpty { profile.username })
                binding.paymentHeader.setPaymentAddressViewIcon(profile.avatarUrl, R.drawable.ic_avatar)
            }
            updateView()
        }
        enterAmountViewModel.dashToFiatDirection.observe(viewLifecycleOwner) { viewModel.isDashToFiatPreferred = it }
        enterAmountViewModel.onContinueEvent.observe(viewLifecycleOwner) {
            lifecycleScope.launch { authenticateOrConfirm() }
        }

        // A send's outcome, once, whether this screen or one recreated meanwhile started it, and
        // only while resumed and unlocked, so that its dialog can be shown (see handleWhenResumed).
        handleWhenResumed(
            viewModel.sendOutcome,
            lockScreenBroadcaster.unlocked,
            viewModel::consumeSendOutcome,
            viewModel::retainSendOutcome
        ) { onSendOutcome(it, this) }

        // The payment may have gone out: Go stays disabled (everythingPlausible() is false from
        // now on) and the warning stays up until the user's Close, which leaves the send screen
        // as its back arrow does; the transaction history shows whether it went out.
        PaymentOutcomeUnknownWarning(this) { activity?.finish() }
            .keepShownWhile(viewModel.paymentOutcomeUnknown, lockScreenBroadcaster.unlocked) { updateView() }
    }

    protected open fun updateView() {
        val isReplaying = viewModel.isBlockchainReplaying.value
        val dryRunException = viewModel.dryRunException
        val state = viewModel.state.value ?: SendCoinsViewModel.State.INPUT
        var errorMessage = ""

        if (isReplaying == true || viewModel.maxBlockedByCatchUp) {
            errorMessage = getString(R.string.send_coins_fragment_hint_replaying)
        } else if (dryRunException != null) {
            log.info("dryRunException:", dryRunException)
            errorMessage = when (dryRunException) {
                is Wallet.DustySendRequested -> getString(R.string.send_coins_error_dusty_send)
                is InsufficientMoneyException -> getErrorMessage(R.string.send_coins_error_insufficient_money)
                is Wallet.CouldNotAdjustDownwards -> getString(R.string.send_coins_error_dusty_send)
                else -> dryRunException.toString()
            }
        }

        enterAmountFragment?.setError(errorMessage)
        enterAmountViewModel.blockContinue = isSendBlocked(
            errorShown = errorMessage.isNotEmpty(),
            paymentPlausible = viewModel.everythingPlausible(),
            // Only with a dry run of the payment shown now: after an amount or
            // payee change the previous one stays published until the next
            // dry run (debounced) starts.
            dryRunConfirmable = viewModel.dryRunSuccessful.value == true && viewModel.currentDryRun() != null,
            shortfallHiddenBehindPin = errorMessage.isEmpty() && viewModel.isCurrentPaymentUnaffordable,
            replaying = viewModel.isBlockchainReplaying.value ?: false
        )

        log.info("enterAmountViewModel.blockContinue = {}, viewModel.dryRunSuccessful.value = {}", enterAmountViewModel.blockContinue, viewModel.dryRunSuccessful.value)

        enterAmountFragment?.setViewDetails(
            getString(
                when (state) {
                    SendCoinsViewModel.State.INPUT -> R.string.send_coins_fragment_button_send
                    SendCoinsViewModel.State.SENDING -> R.string.send_coins_sending_msg
                    SendCoinsViewModel.State.SENT -> R.string.send_coins_sent_msg
                    SendCoinsViewModel.State.FAILED -> R.string.send_coins_failed_msg
                }
            )
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_REACHED_WHILE_LOCKED, reachedWhileLocked)
        outState.putLong(STATE_LOCK_COUNT, (requireActivity() as LockScreenActivity).lockCount)
    }

    /**
     * On a locked session, a PIN entered on this screen counts only until the screen is left: it
     * does not unlock the session (only the lock screen's does), so no later lock would be seen
     * to end it. Also covers a lock not reported yet: the device was locked, or the timeout
     * passed, and the auto-logout timer has not ticked since. Before the first draw.
     */
    override fun onStart() {
        super.onStart()
        // A fingerprint accepted while the screen was away is delivered after this: too late. Not
        // cancelled in onStop, where the pending prompt may already be the next activity's. While
        // the lock screen is up the prompt is its own (a payment link opened on a locked wallet
        // attaches this screen under it), and this screen's was cancelled when it locked.
        if ((activity as? LockScreenActivity)?.lockScreenDisplayed == false) {
            viewModel.biometricHelper.cancelPending()
        }
        if (readLockedNow()) {
            onSessionLocked()
        }
    }

    /**
     * Leaving the screen ends an open PIN prompt (Send, the balance eye, Max, or the PIN after
     * Confirm) as cancelled. Otherwise a PIN checked while the screen is away would be delivered
     * when it starts again, after [onStart] revoked the authorization, and count again. Only the
     * PIN prompt: a confirmation asks again ([ensureStillAuthorized]), and the message of a failed
     * send must stay.
     */
    override fun onStop() {
        super.onStop()
        if (!requireActivity().isChangingConfigurations) {
            requireActivity().supportFragmentManager.fragments
                .filterIsInstance<CheckPinDialog>()
                .forEach { it.dismissAllowingStateLoss() }
        }
    }

    protected fun getErrorMessage(@StringRes errorMessage: Int): String {
        val shown = isShortfallShown(
            balanceBehindPin = requirePinForBalance,
            reachedWhileLocked = reachedWhileLocked,
            authorized = userAuthorizedDuring
        )
        return if (shown) getString(errorMessage) else ""
    }

    open suspend fun authenticateOrConfirm() {
        if (!viewModel.everythingPlausible()) {
            return
        }

        if (!userAuthorizedDuring || viewModel.isSpendingConfirmationEnabled) {
            if (!authenticate(pinOnly = !viewModel.allowBiometric())) return
        }

        if (viewModel.everythingPlausible() && viewModel.currentDryRun() != null) {
            showPaymentConfirmation()
        }

        updateView()
    }

    /** Asks for the PIN (or biometrics); true if it now counts for this screen. */
    private suspend fun authenticate(pinOnly: Boolean): Boolean {
        val locksBefore = (activity as? LockScreenActivity)?.lockCount
        authManager.authenticate(requireActivity(), pinOnly) ?: return false
        // The wallet locked while the PIN was being checked, here or in another activity: that lock
        // ends it too.
        val host = activity as? LockScreenActivity
        if (host?.lockScreenDisplayed != false || host.lockCount != locksBefore) return false
        userAuthorizedDuring = true
        return true
    }

    /**
     * Before a confirmed payment is submitted: true if the PIN entered on this screen still counts,
     * or is entered again now. The confirmation dialog stays open while the app is in the
     * background, and the authorization may have been revoked meanwhile ([onSessionLocked]).
     * [amount] is the confirmed one: the amount entered may be another by now.
     */
    protected suspend fun ensureStillAuthorized(amount: Coin): Boolean =
        userAuthorizedDuring || authenticate(pinOnly = !viewModel.allowBiometric(amount))

    private fun handleGo(autoAcceptContactRequest: Boolean, confirmed: SendCoinsViewModel.DryRunResult) {
        if (viewModel.currentDryRun() == null) {
            log.error("illegal state: no dry run of the current payment")
            return
        }

        val editedAmount = enterAmountViewModel.amount.value ?: return
        val rate = enterAmountViewModel.selectedExchangeRate.value
        val exchangeRate = rate?.fiat?.let { ExchangeRate(Coin.COIN, it.toDashjFiat()) }

        // The view model runs the send, so a recreation of this screen cannot cancel it once it
        // may be on the network; its outcome is handled in onSendOutcome, by this screen or the
        // recreated one.
        // Only the payment the dialog showed is submitted.
        val started = viewModel.submitPayment(
            editedAmount.toDashjCoin(),
            exchangeRate,
            autoAcceptContactRequest,
            confirmed
        )
        if (started) {
            viewModel.logSend()

            if (enterAmountFragment?.maxSelected == true) {
                viewModel.logEvent(AnalyticsConstants.SendReceive.ENTER_AMOUNT_MAX)
            }
        } else {
            // Nothing was sent: a send is already in progress, or an earlier one's outcome is
            // unknown (the screen already shows that).
            log.info("send refused: a send is in progress or an earlier outcome is unknown")
        }
    }

    /** What follows a send the view model ran; the view model is already back to INPUT. */
    private suspend fun onSendOutcome(
        outcome: SendCoinsViewModel.SendOutcome,
        delivery: OutcomeDelivery
    ): Boolean {
        when (outcome) {
            is SendCoinsViewModel.SendOutcome.Sent ->
                onSignAndSendPaymentSuccess(outcome.txId, outcome.autoAcceptContactRequest)
            is SendCoinsViewModel.SendOutcome.Failed -> {
                val ex = outcome.exception
                // Reported once: a failure is not shown again after a recreation or the lock,
                // and a restored copy of its dialog still closes.
                delivery.markAnswered()
                viewModel.logSendError(args.paymentIntent.source)
                log.info("send exception: ", ex)
                when (ex) {
                    is InsufficientMoneyException -> showInsufficientMoneyDialog(ex.missing ?: Coin.ZERO)
                    is KeyCrypterException -> showFailureDialog(ex)
                    is Wallet.CouldNotAdjustDownwards -> showEmptyWalletFailedDialog()
                    else -> showFailureDialog(ex)
                }
            }
        }
        return true
    }

    protected open suspend fun showPaymentConfirmation() {
        // One snapshot of the dry run of the payment shown now: its fee, its
        // send-all decision and the amount it checked, never mixed with
        // another dry run's.
        val dryRun = viewModel.currentDryRun() ?: return
        val address = viewModel.basePaymentIntent.getAddress(Constants.ADDRESS_NETWORK) ?: return

        // Post-cutover the dry-run does not complete the tx (no inputs attached),
        // so tx.fee is null; fall back to the deterministic display-only estimate.
        // Pre-cutover tx.fee is set by completeTx and the fallback is never used.
        val txFee = dryRun.shownFee
        val amount: Coin?
        val total: String?

        if (dryRun.emptyWallet) {
            amount = txFee?.let { dryRun.amount.minus(it) } ?: dryRun.amount
            total = dryRun.amount.toPlainString()
        } else {
            amount = dryRun.amount
            total = amount.add(txFee ?: Coin.ZERO).toPlainString()
        }

        val rate = enterAmountViewModel.selectedExchangeRate.value
        val exchangeRate = rate?.let {
            org.dash.wallet.common.money.ExchangeRate(org.dash.wallet.common.money.Coin.COIN, rate.fiat)
        }
        val amountStr = amount?.let { MonetaryFormat.BTC.noCode().format(it).toString() } ?: ""
        val fee = txFee?.toPlainString() ?: ""

        var dashPayProfile: DashPayProfile? = null

        if (viewModel.contactData.value?.requestReceived == true) {
            dashPayProfile = viewModel.contactData.value?.dashPayProfile
        }

        val isPendingContactRequest = viewModel.contactData.value?.isPendingRequest == true
        val username = dashPayProfile?.username
        val displayName = (dashPayProfile?.displayName ?: "").ifEmpty { username }
        val avatarUrl = dashPayProfile?.avatarUrl

        val dialog = ConfirmTransactionDialog()
        val confirmed = dialog.show(
            requireActivity(),
            address,
            amountStr,
            exchangeRate,
            fee,
            total ?: "",
            null,
            null,
            null,
            username,
            displayName,
            avatarUrl,
            isPendingContactRequest
        )

        if (confirmed == true && ensureStillAuthorized(dryRun.amount)) {
            handleGo(dialog.autoAcceptContactRequest, dryRun)
        }
    }

    private fun onSignAndSendPaymentSuccess(txId: Sha256Hash, autoAcceptContactRequest: Boolean) {
        viewModel.logSendSuccess(enterAmountViewModel.dashToFiatDirection.value ?: true, args.paymentIntent.source)
        val callingActivity = requireActivity().callingActivity

        if (callingActivity != null) {
            log.info("returning result to calling activity: {}", callingActivity.flattenToString())
            val resultIntent = Intent()
            BitcoinIntegration.transactionHashToResult(
                resultIntent,
                txId.toString()
            )
            requireActivity().setResult(Activity.RESULT_OK, resultIntent)
        }

        showTransactionResult(txId, autoAcceptContactRequest)
        playSentSound()
        requireActivity().finish()
    }

    protected fun showTransactionResult(txId: Sha256Hash, autoAcceptContactRequest: Boolean) {
        if (!isAdded) {
            return
        }

        val contactData = viewModel.contactData.value

        if (autoAcceptContactRequest && contactData != null) {
            dashPayViewModel.sendContactRequest(contactData.dashPayProfile.userId)
        }

        val transactionResultIntent = TransactionResultActivity.createIntent(
            requireActivity(),
            requireActivity().intent.action,
            txId,
            false,
            contactData
        )
        startActivity(transactionResultIntent)
    }

    protected fun playSentSound() {
        if (!viewModel.shouldPlaySounds) {
            return
        }

        // play sound effect
        val soundResId = resources.getIdentifier(
            SEND_COINS_SOUND,
            "raw",
            requireActivity().packageName
        )

        if (soundResId > 0) {
            RingtoneManager.getRingtone(
                requireActivity(),
                Uri.parse("android.resource://" + requireActivity().packageName + "/" + soundResId)
            )
                .play()
        }
    }

    private fun updateBalanceLabel(balance: Coin, rate: org.dash.wallet.common.data.entity.ExchangeRate?) {
        val exchangeRate = rate?.let { ExchangeRate(Coin.COIN, it.fiat.toDashjFiat()) }
        var balanceText = viewModel.dashFormat.format(balance).toString()
        exchangeRate?.let { balanceText += " ~ ${exchangeRate.coinToFiat(balance).toFormattedString()}" }
        binding.paymentHeader.setBalanceValue(balanceText)
    }

    protected suspend fun showInsufficientMoneyDialog(missing: Coin) {
        if (!isAdded) {
            return
        }
        val msg = StringBuilder(
            getString(
                R.string.send_coins_fragment_insufficient_money_msg1,
                viewModel.dashFormat.format(missing)
            )
        )

        val pending = viewModel.getPendingBalance()

        if (pending.signum() > 0) {
            msg.append("\n\n")
                .append(getString(R.string.send_coins_fragment_pending, viewModel.dashFormat.format(pending)))
        }

        val mayEditAmount = viewModel.basePaymentIntent.mayEditAmount()

        if (mayEditAmount) {
            msg.append("\n\n")
                .append(getString(R.string.send_coins_fragment_insufficient_money_msg2))
        }

        var positiveAction = ""
        val negativeAction: String

        if (mayEditAmount) {
            positiveAction = getString(R.string.send_coins_options_empty)
            negativeAction = getString(R.string.button_cancel)
        } else {
            negativeAction = getString(R.string.button_dismiss)
        }

        val useMax = AdaptiveDialog.create(
            R.drawable.ic_warning_filled,
            getString(R.string.send_coins_fragment_insufficient_money_title),
            msg.toString(),
            negativeAction,
            positiveAction
        ).showAsync(requireActivity())

        if (mayEditAmount && useMax == true) {
            enterAmountFragment?.applyMaxAmount()
        }
    }

    protected suspend fun showEmptyWalletFailedDialog() {
        if (!isAdded) {
            return
        }
        AdaptiveDialog.create(
            R.drawable.ic_error,
            getString(R.string.send_coins_fragment_empty_wallet_failed_title),
            getString(R.string.send_coins_fragment_hint_empty_wallet_failed),
            getString(R.string.button_dismiss),
            null
        ).showAsync(requireActivity())
    }

    protected suspend fun showFailureDialog(exception: Exception) {
        if (!isAdded) {
            return
        }
        // Type-precise mapping (classifySendFailure): only the SDK engine's
        // closed funding gate may be blamed on syncing — the 11.10.44 on-device
        // bug showed "wallet is not fully synced" for a self-send that failed
        // for ROUTABILITY on a fully-synced wallet. Post-cutover internal
        // exception text is machinery and is never rendered verbatim; every
        // other exception keeps the original verbatim rendering.
        val kind = classifySendFailure(exception)
        if (kind == SendFailureKind.OUTCOME_UNKNOWN && viewModel.paymentOutcomeUnknown.value) {
            // This screen's own send: shown, with a Close that leaves, from paymentOutcomeUnknown.
            return
        }
        val message = when (kind) {
            SendFailureKind.NOT_SYNCED -> getString(R.string.send_coins_fragment_hint_replaying)
            SendFailureKind.NOT_SUPPORTED -> getString(R.string.send_coins_error_not_supported)
            SendFailureKind.SIGNER_LOCKED -> getString(R.string.send_coins_error_signer_locked)
            SendFailureKind.PAYMENT_STILL_CONFIRMING -> getString(R.string.payment_still_confirming)
            SendFailureKind.OUTCOME_UNKNOWN -> getString(R.string.payment_outcome_unknown_message)
            SendFailureKind.CONTACT_PAYMENT_NOT_RECORDED ->
                getString(R.string.send_coins_error_contact_payment_not_recorded)
            SendFailureKind.GENERIC_INTERNAL -> getString(R.string.send_coins_error_generic)
            SendFailureKind.VERBATIM -> exception.toString()
        }
        val maybeSent = kind == SendFailureKind.OUTCOME_UNKNOWN
        AdaptiveDialog.create(
            if (maybeSent) R.drawable.ic_warning else R.drawable.ic_error,
            getString(if (maybeSent) R.string.payment_submission_pending_title else R.string.send_coins_error_msg),
            message,
            getString(R.string.button_dismiss),
            null
        ).showAsync(requireActivity())
    }

    private suspend fun revealOrHideBalance(requirePin: Boolean) {
        val isRevealing = !binding.paymentHeader.revealBalance

        if (isRevealing && requirePin && !userAuthorizedDuring) {
            if (!authenticate(pinOnly = false)) return
            // The PIN uncovers what was hidden behind it: a shortfall of the amount already entered
            // is shown now, not only after the next amount edit or dry run.
            updateView()
        }

        binding.paymentHeader.triggerRevealBalance()
        viewModel.logEvent(
            if (binding.paymentHeader.revealBalance) {
                AnalyticsConstants.SendReceive.ENTER_AMOUNT_SHOW_BALANCE
            } else {
                AnalyticsConstants.SendReceive.ENTER_AMOUNT_HIDE_BALANCE
            }
        )
        viewModel.maxOutputAmount.value?.let { balance ->
            updateBalanceLabel(balance, enterAmountViewModel.selectedExchangeRate.value)
        }
    }
}

/**
 * Whether Send stays disabled on the enter-amount screen ([SendCoinsFragment.updateView]).
 *
 * Disabled while an error is shown, the payment is not plausible, the chain is replaying, or
 * there is no successful dry run of the payment shown now ([dryRunConfirmable]) — except when
 * that dry run found a shortfall the screen does not show because the balance is behind the PIN
 * ([shortfallHiddenBehindPin]: a contact or quick-scan send reached while the wallet was locked,
 * before the PIN was entered; see [isShortfallShown]).
 * Disabling Send then would tell the same as the message, with no reason given; instead Send
 * asks for the PIN, after which the shortfall is shown ([SendCoinsFragment.authenticateOrConfirm]
 * confirms only with a successful dry run, so nothing is sent).
 */
internal fun isSendBlocked(
    errorShown: Boolean,
    paymentPlausible: Boolean,
    dryRunConfirmable: Boolean,
    shortfallHiddenBehindPin: Boolean,
    replaying: Boolean
): Boolean = errorShown || !paymentPlausible || replaying || (!dryRunConfirmable && !shortfallHiddenBehindPin)

/**
 * Whether an error that hints at the balance ([SendCoinsFragment.getErrorMessage], e.g. "Insufficient
 * funds") is shown. A screen that hides the balance behind the PIN ([balanceBehindPin]: a contact send
 * or a quick scan) hides it too until the PIN is entered ([authorized]) — but only when reached without
 * an unlocked session ([reachedWhileLocked]: the lock screen's Scan to Send, or a shortcut or widget
 * scan after the session timed out). Reached from the unlocked app, it is shown right away, and Send
 * is disabled with it as reason ([isSendBlocked]).
 */
internal fun isShortfallShown(
    balanceBehindPin: Boolean,
    reachedWhileLocked: Boolean,
    authorized: Boolean
): Boolean = !balanceBehindPin || !reachedWhileLocked || authorized

/**
 * Whether the send screen counts as reached without an unlocked session, for [isShortfallShown].
 * A quick scan ([quickScan]: the lock screen's Scan to Send, the launcher shortcut, the widget)
 * always does while auto-logout is on ([autoLogoutEnabled]): its scanner suspends the auto-logout
 * timer (resetting it), so [walletLockedNow] may read unlocked though no PIN was entered. With
 * auto-logout off there is no session to unlock. Otherwise the session's lock state
 * ([LockScreenActivity.isWalletLockedNow]).
 */
internal fun isLockedForShortfall(
    quickScan: Boolean,
    autoLogoutEnabled: Boolean,
    walletLockedNow: Boolean
): Boolean = walletLockedNow || (quickScan && autoLogoutEnabled)
