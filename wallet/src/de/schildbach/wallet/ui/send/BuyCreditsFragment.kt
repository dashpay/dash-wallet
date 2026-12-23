package de.schildbach.wallet.ui.send

import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.drop
import de.schildbach.wallet.data.CreditBalanceInfo
import androidx.work.WorkInfo
import de.schildbach.wallet.service.platform.work.PerformTopUpOperation
import de.schildbach.wallet.service.platform.work.PerformTopUpWorker
import de.schildbach.wallet.service.work.BaseWorker
import de.schildbach.wallet.ui.more.tools.ConfirmTopUpDialogFragment
import de.schildbach.wallet_test.R
import kotlinx.coroutines.launch
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.services.PaymentStillConfirmingException
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.slf4j.LoggerFactory
import de.schildbach.wallet.util.toNeutralCoin

class BuyCreditsFragment : SendCoinsFragment() {
    companion object {
        private val log = LoggerFactory.getLogger(BuyCreditsFragment::class.java)

        /**
         * The smallest top-up this screen accepts (INCLUSIVE bound) — the
         * same figure the worker refuses to adjust below, which is the FFI's
         * inclusive MIN_TOP_UP_DUFFS floor. Anything the screen lets through
         * must be an amount Platform accepts.
         */
        private val MIN_TOP_UP = Coin.valueOf(PerformTopUpWorker.PLATFORM_TOP_UP_FLOOR_DUFFS)
    }

    private val buyCreditsViewModel by viewModels<BuyCreditsViewModel>()

    /**
     * Set once THIS view has seen the purchase actually running. WorkManager
     * replays the last finished unique work to a new observer, so a terminal
     * state delivered before any active state is a leftover from a previous
     * visit — acting on it would re-fire the failure dialog (or finish the
     * screen) on entry. This gate is what the old global pruneWork() bought,
     * without erasing every other feature's finished work records.
     */
    private var sawActiveTopUp = false

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.paymentHeader.setTitle(getString(R.string.credit_balance_button_buy))
        enterAmountViewModel.setMinAmount(MIN_TOP_UP, isIncludedMin = true)
        binding.paymentHeader.setPreposition("")
        // (The base's `viewModel.isAssetLock = true` dashj tripwire is gone
        // with the dashj purchase path: handleGo is overridden to the SDK
        // worker and can never reach signAndSendPayment.)

        // Show what the identity already holds, under the amount field.
        //
        // Collected on viewLifecycleOwner under repeatOnLifecycle(STARTED),
        // which is AFTER onViewCreated — so the child EnterAmountFragment's
        // view exists and setMessage() cannot blow up on its LifecycleOwner
        // (the 11.10.89 crash), with the null check below covering a view torn
        // down by a config change or backgrounding.
        //
        // Deliberately NOT drop(1). A StateFlow replays its current value on
        // subscribe, and whether that value is the initial null or the real
        // balance is a RACE against the load started in the ViewModel's init.
        // Dropping it was correct only in the slow case; when the balance had
        // already resolved, the replayed value WAS the balance, it got
        // discarded, and no further emission ever came — so the label silently
        // never appeared (observed in the field on 11.10.93 while the same
        // build showed it on a slower device).
        // Re-read on every visit, not just on ViewModel construction: a read
        // that failed because DAPI was unreachable must not leave the label
        // reading "unavailable" for the rest of the ViewModel's life.
        buyCreditsViewModel.refreshIdentityBalance()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                buyCreditsViewModel.identityBalance.collect {
                    // The child fragment's view can still be down (config change,
                    // backgrounded): setMessage() would touch a dead binding.
                    if (enterAmountFragment?.view != null) {
                        updateView()
                    }
                }
            }
        }
        // Observe from view creation, ONCE per view: re-observing on every
        // purchase stacked observers (two failure dialogs on the second
        // failed purchase in one session), and observing only after Continue
        // hid the spinner from a user re-entering mid-purchase.
        observeTopUpWork()
    }

    override fun updateView() {
        val isReplaying = viewModel.isBlockchainReplaying.value

        if (isReplaying != true && viewModel.isInsufficientFunds) {
            val errorMessage = getErrorMessage(R.string.credit_balance_insufficient_error_message)
            enterAmountFragment?.setError(errorMessage)
            return
        }

        // Below the top-up minimum the Continue button greys out; say WHY
        // instead of leaving the user guessing (the button enables AT the
        // minimum — inclusive, matching the FFI floor).
        val entered = enterAmountViewModel.amount.value
        if (entered != null && entered.isPositive && entered.isLessThan(MIN_TOP_UP)) {
            enterAmountFragment?.setError(
                getString(R.string.buy_credits_below_minimum, MIN_TOP_UP.toFriendlyString())
            )
            return
        }
        enterAmountFragment?.setError("")

        // if there is no value (null) or it is zero, then display the message in the
        // enter amount fragment using 0.01 DASH
        val amount = entered ?: Coin.CENT
        val operations = if (amount.isZero) {
            Coin.CENT.value
        } else {
            amount.value
        } / CreditBalanceInfo.MAX_OPERATION_COST_COIN
        val estimate = getString(
            R.string.buy_credits_estimated_items,
            if (amount.isZero) { Coin.CENT } else { amount }.toFriendlyString(),
            operations,
            operations
        )
        // Always show the row, never omit it. Showing zero would wrongly read
        // as "you have no credits", but hiding it entirely is worse for the
        // reason this label exists: a support screenshot then cannot distinguish
        // "the balance could not be read" from "this build lacks the feature".
        // An explicit "unavailable" says which.
        val balance = buyCreditsViewModel.identityBalance.value
        val balanceText = balance?.toFriendlyString()
            ?: getString(R.string.buy_credits_current_identity_balance_unavailable)
        enterAmountFragment?.setMessage(
            estimate + "\n" + getString(
                R.string.buy_credits_current_identity_balance,
                balanceText
            )
        )

        super.updateView()
    }

    override suspend fun showPaymentConfirmation() {
        // The dialog reads the amount and rate it displays from the shared
        // SendCoinsViewModel and its own ViewModel, so nothing is computed or
        // passed here. (The dashj dry-run figures this method used to derive —
        // fee, total, send-max amount — were never read by anything, and the
        // null `tx.fee` post-cutover made deriving them a crash risk.)
        val dialog = ConfirmTopUpDialogFragment()
        dialog.show(requireActivity()) { confirmed ->
            if (confirmed) {
                lifecycleScope.launch {
                    if (ensureStillAuthorized()) {
                        handleGo()
                    }
                }
            }
        }
    }

    /**
     * Phase 2/3 (MO-998): SDK-only — the dashj purchase path
     * (signAndSendAssetLock + TopupIdentityWorker) is deleted. Pre-cutover,
     * [de.schildbach.wallet.service.platform.sdk.SdkTransparentTopUp]'s
     * fail-closed gate refuses with NotBroadcast and nothing is spent.
     */
    /**
     * Whether [amount] is a MAX ("spend everything") purchase — the whole
     * spendable balance, keyed off the SDK-overlaid balance (dashj's is held
     * at 0 post-cutover). Same rule the shielded Internal Transfer screen
     * uses (`amount == availableBalance` in ShieldedTransferViewModel).
     */
    private fun isMaxSpend(amount: Coin): Boolean {
        val available = viewModel.maxOutputAmount.value?.toNeutralCoin() ?: return false
        return available.isPositive && amount.isGreaterThanOrEqualTo(available)
    }

    private suspend fun handleGo() {
        val editedAmount = enterAmountViewModel.amount.value ?: return
        // MAX follows the shielded Internal Transfer pattern: submit the FULL
        // balance and let the worker make ONE fee-adjusted retry when the
        // asset-lock coin selection comes up short pre-broadcast (the exact
        // L1 fee is unknowable app-side). See PerformTopUpWorker.
        val maxSpend = enterAmountFragment?.maxSelected == true || isMaxSpend(editedAmount)
        handleSdkTopUp(editedAmount.value, maxSpend)
        viewModel.resetState()
    }

    /**
     * The purchase runs as UNIQUE background work ([PerformTopUpWorker] via
     * the ViewModel) so a lock screen / rotation / process death cannot
     * cancel it mid-flight; this screen only OBSERVES the work. Success →
     * finish (the credits UI shows the new balance on return); failure with
     * nothing spent → standard error dialog, retry-safe; unconfirmed →
     * the recovery worker completes any tracked lock in the background and
     * the user is told NOT to retry.
     */
    private suspend fun handleSdkTopUp(amountDuffs: Long, isMaxSpend: Boolean) {
        // An earlier payment's inputs are still exposed to coin selection: say so here, before
        // any work is queued. The worker's pipeline re-checks (the state can change in between).
        if (buyCreditsViewModel.isPaymentStillConfirming()) {
            showFailureDialog(PaymentStillConfirmingException("top-up refused: a payment is still confirming"))
            return
        }
        // PRE-FLIGHT funding eligibility: the asset-lock build only selects
        // FINAL (confirmed/IS-locked) BIP44 coins — refuse HERE, before the
        // spend attempt, when a display balance backed by non-final or
        // out-of-account outputs cannot fund the lock (fail-open on any
        // preflight hiccup; the real build stays authoritative). A MAX spend
        // is preflighted on its fee-adjusted retry amount — the full balance
        // can never clear the preflight's fee headroom by definition.
        if (!buyCreditsViewModel.canFundTopUp(amountDuffs, isMaxSpend)) {
            AdaptiveDialog.create(
                R.drawable.ic_error,
                getString(R.string.credit_balance_button_buy),
                getString(
                    R.string.buy_credits_funds_settling,
                    Coin.valueOf(amountDuffs).toFriendlyString()
                ),
                getString(R.string.button_dismiss),
                null
            ).showAsync(requireActivity())
            return
        }
        buyCreditsViewModel.startTopUp(amountDuffs, isMaxSpend)
    }

    private fun observeTopUpWork() {
        buyCreditsViewModel.topUpWorkStatus().observe(viewLifecycleOwner) { infos ->
            val work = infos.lastOrNull() ?: return@observe
            when (work.state) {
                WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED -> {
                    sawActiveTopUp = true
                    // Progress circle on the Send button for as long as the
                    // purchase is actually running — the screen must stay
                    // busy until the work reaches a terminal state, because
                    // a FAILURE must be shown HERE (closing at the SDK
                    // hand-off was tried and reverted: it silenced every
                    // post-hand-off failure dialog, e.g. a MAX retry refused
                    // below the Platform floor). A MAX purchase waiting for
                    // a chain-locked block legitimately holds this spinner
                    // for minutes; the purchase itself survives the screen
                    // (unique work + recovery worker) if the user backs out.
                    enterAmountFragment?.setContinueLoading(true)
                }
                WorkInfo.State.SUCCEEDED -> {
                    if (!sawActiveTopUp) return@observe
                    // Deliberately do NOT clear the loading state: the screen
                    // is about to finish, and re-enabling the button first
                    // leaves a brief window where it looks tappable again.
                    log.info(
                        "SDK top-up credited; new balance {}",
                        work.outputData.getLong(PerformTopUpWorker.KEY_NEW_BALANCE, -1)
                    )
                    onSdkTopUpSuccess()
                }
                WorkInfo.State.FAILED -> {
                    if (!sawActiveTopUp) return@observe
                    enterAmountFragment?.setContinueLoading(false)
                    val ambiguous = work.outputData.getBoolean(PerformTopUpWorker.KEY_AMBIGUOUS, false)
                    val reason = work.outputData.getString(BaseWorker.KEY_ERROR_MESSAGE) ?: "top-up failed"
                    val stillConfirming =
                        work.outputData.getBoolean(PerformTopUpWorker.KEY_PAYMENT_STILL_CONFIRMING, false)
                    log.warn("SDK top-up failed (ambiguous={}): {}", ambiguous, reason)
                    lifecycleScope.launch {
                        when {
                            ambiguous -> showSdkTopUpAmbiguousDialog()
                            stillConfirming -> showFailureDialog(PaymentStillConfirmingException(reason))
                            else -> showFailureDialog(Exception(reason))
                        }
                    }
                }
                WorkInfo.State.CANCELLED -> enterAmountFragment?.setContinueLoading(false)
            }
        }
    }

    private fun onSdkTopUpSuccess() {
        // The SDK fuses the asset-lock build with the Platform top-up
        // registration, so there is no dashj funding tx to return to a calling
        // activity or to show on the TransactionResult screen. Buy Credits is
        // always launched via startActivity (no result expected).
        playSentSound()
        requireActivity().finish()
    }

    private suspend fun showSdkTopUpAmbiguousDialog() {
        if (!isAdded) {
            return
        }
        AdaptiveDialog.create(
            R.drawable.ic_error,
            getString(R.string.credit_balance_button_buy),
            getString(R.string.buy_credits_topup_unconfirmed),
            getString(R.string.button_dismiss),
            null
        ).showAsync(requireActivity())
    }
}