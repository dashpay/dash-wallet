/*
 * Copyright 2019 Dash Core Group.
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

package de.schildbach.wallet.ui.transactions

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import de.schildbach.wallet.ui.main.MainActivity

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.ui.dashpay.transactions.PrivateMemoDialog
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.TransactionResultViewModel
import de.schildbach.wallet.ui.compose_views.ComposeBottomSheet
import de.schildbach.wallet.ui.dashpay.user.DashPayUserBottomSheet
import de.schildbach.wallet.ui.more.ContactSupportDialogFragment
import de.schildbach.wallet.ui.payments.username.ShieldedPaymentSuccess
import de.schildbach.wallet.ui.send.SendCoinsActivity
import de.schildbach.wallet.ui.util.viewOnBlockExplorer
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.ActivitySuccessfulTransactionBinding
import de.schildbach.wallet_test.databinding.TransactionResultContentBinding
import kotlinx.coroutines.flow.filterNotNull
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.data.Status
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.util.observe
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * @author Samuel Barbosa
 */
@AndroidEntryPoint
class TransactionResultActivity : LockScreenActivity() {
    private val log = LoggerFactory.getLogger(javaClass.simpleName)

    companion object {
        private const val EXTRA_TX_ID = "tx_id"
        private const val EXTRA_USER_AUTHORIZED_RESULT_EXTRA = "user_authorized_result_extra"
        private const val EXTRA_USER_AUTHORIZED = "user_authorized"
        private const val EXTRA_PAYMENT_MEMO = "payee_name"
        private const val EXTRA_PAYEE_VERIFIED_BY = "payee_verified_by"
        private const val EXTRA_USER_DATA = "user_data"
        private const val EXTRA_SHIELDED_PAYMENT = "shielded_payment"
        private const val STATE_PENDING_FINISH = "pending_finish_on_sheet_dismiss"
        private const val EXTRA_SWEEP = "sweep"

        @JvmStatic
        fun createIntent(
            context: Context,
            action: String? = null,
            transaction: Transaction,
            userAuthorized: Boolean
        ): Intent {
            return createIntent(context, action, transaction, userAuthorized, null, null)
        }

        @JvmStatic
        fun createIntent(
            context: Context,
            transaction: Transaction,
            userAuthorized: Boolean,
            payeeName: String? = null,
            payeeVerifiedBy: String? = null
        ): Intent {
            return createIntent(context, null, transaction, userAuthorized, payeeName, payeeVerifiedBy)
        }

        fun createIntent(
            context: Context,
            action: String?,
            transaction: Transaction,
            userAuthorized: Boolean,
            paymentMemo: String? = null,
            payeeVerifiedBy: String? = null
        ): Intent {
            return Intent(context, TransactionResultActivity::class.java).apply {
                setAction(action)
                putExtra(EXTRA_TX_ID, transaction.txId)
                putExtra(EXTRA_USER_AUTHORIZED, userAuthorized)
                putExtra(EXTRA_PAYMENT_MEMO, paymentMemo)
                putExtra(EXTRA_PAYEE_VERIFIED_BY, payeeVerifiedBy)
            }
        }

        /**
         * For a paper-wallet sweep: built and signed by dashj, never by the SDK, so after the
         * cutover the sheet does not wait for an SDK row the SDK need never write.
         */
        @JvmStatic
        fun createSweepIntent(context: Context, transaction: Transaction, userAuthorized: Boolean): Intent =
            createIntent(context, null, transaction, userAuthorized).putExtra(EXTRA_SWEEP, true)

        /**
         * For a send that reports only its txid (no dashj [Transaction] in hand), e.g. an SDK-built
         * asset lock. [txId] is the transaction hash as [Transaction.getTxId] returns it
         * (`Sha256Hash.wrap` of the display-order hex).
         */
        @JvmStatic
        @JvmOverloads
        fun createIntent(
            context: Context,
            txId: Sha256Hash,
            userAuthorized: Boolean,
            userData: UsernameSearchResult? = null
        ): Intent {
            return Intent(context, TransactionResultActivity::class.java).apply {
                putExtra(EXTRA_TX_ID, txId)
                putExtra(EXTRA_USER_AUTHORIZED, userAuthorized)
                if (userData != null) putExtra(EXTRA_USER_DATA, userData)
            }
        }

        /**
         * The result of a send that reports only its txid, from a screen that was started with
         * [action] (which decides where closing the result goes).
         */
        @JvmStatic
        fun createIntent(
            context: Context,
            action: String?,
            txId: Sha256Hash,
            userAuthorized: Boolean,
            userData: UsernameSearchResult?
        ): Intent {
            return createIntent(context, txId, userAuthorized, userData).apply { setAction(action) }
        }

        /**
         * For a private payment to a username the SDK confirmed sent (MO-1248): it has no Core
         * transaction, so the screen shows [success] as the completed operation recorded it.
         * Close opens the recipient's profile, as after a Core payment to a DashPay user.
         */
        fun createIntent(context: Context, success: ShieldedPaymentSuccess): Intent {
            return Intent(context, TransactionResultActivity::class.java).apply {
                putExtra(EXTRA_SHIELDED_PAYMENT, success)
                putExtra(EXTRA_USER_AUTHORIZED, false)
            }
        }

        @JvmStatic
        fun createIntent(context: Context, action: String?, transaction: Transaction, userAuthorized: Boolean,
                         userData: UsernameSearchResult?): Intent {
            return Intent(context, TransactionResultActivity::class.java).apply {
                setAction(action)
                putExtra(EXTRA_TX_ID, transaction.txId)
                putExtra(EXTRA_USER_AUTHORIZED, userAuthorized)
                putExtra(EXTRA_USER_DATA, userData)
            }
        }
    }

    private lateinit var transactionResultViewBinder: TransactionResultViewBinder

    private val isUserAuthorised: Boolean by lazy {
        intent.extras!!.getBoolean(EXTRA_USER_AUTHORIZED)
    }

    private val userData by lazy {
        intent.extras!!.getParcelable<UsernameSearchResult>(EXTRA_USER_DATA)
    }

    private val viewModel: TransactionResultViewModel by viewModels()
    // True once we've deferred finish() to the dismissal of a DashPayUserBottomSheet. Persisted so a
    // configuration change (rotation) re-arms the lifecycle callback and dismissing the recreated
    // sheet still exits the flow instead of stranding the user on this screen.
    private var pendingFinishOnSheetDismiss = false
    /** The SDK sheet has been bound in this activity instance ([bindSdkSheet]). */
    private var sdkSheetBound = false
    private lateinit var binding: ActivitySuccessfulTransactionBinding
    private lateinit var contentBinding: TransactionResultContentBinding
    @Inject
    lateinit var dashPayProfileDao: DashPayProfileDao

    @SuppressLint("SetTextI18n")
    override fun onCreateWithWallet(savedInstanceState: Bundle?) {
        super.onCreateWithWallet(savedInstanceState)

        // Re-arm the deferred finish before the recreated sheet runs its lifecycle, so dismissing
        // the restored DashPayUserBottomSheet still finishes this host activity.
        if (savedInstanceState?.getBoolean(STATE_PENDING_FINISH) == true) {
            finishWhenUserSheetDismissed()
        }

        val shieldedPayment = intent.getParcelableExtra<ShieldedPaymentSuccess>(EXTRA_SHIELDED_PAYMENT)
        if (shieldedPayment != null) {
            showShieldedPayment(shieldedPayment)
            return
        }

        val txId = intent.getSerializableExtra(EXTRA_TX_ID) as? Sha256Hash

        if (txId == null) {
            log.warn("no transaction id in the intent, closing")
            finish()
            return
        }

        if (intent.extras?.getBoolean(EXTRA_USER_AUTHORIZED_RESULT_EXTRA, false) == true) {
            intent.putExtra(INTENT_EXTRA_KEEP_UNLOCKED, true)
        }

        binding = ActivitySuccessfulTransactionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        contentBinding = TransactionResultContentBinding.bind(binding.container)
        transactionResultViewBinder = TransactionResultViewBinder(
            walletData.wallet!!,
            configuration.format.noCode(),
            contentBinding
        ) {
            // The sheet is hosted by this activity's FragmentManager, so don't finish() here —
            // that would tear the sheet down along with the activity. Dismissing the sheet
            // returns the user to this transaction result screen.
            DashPayUserBottomSheet.newInstance(it).show(this)
        }

        // A send's result: after the cutover the SDK made it, so the sheet waits for the SDK row.
        // A sweep is dashj's, and is shown from dashj when the SDK does not hold it or cannot be read.
        val sweep = intent.getBooleanExtra(EXTRA_SWEEP, false)
        viewModel.init(txId, awaitSdkRow = !sweep, dashjAuthored = sweep)
        // Whichever source serves the sheet, and before it has: closing never waits for it.
        binding.transactionCloseBtn.setOnClickListener { onTransactionDetailsDismiss() }
        contentBinding.reportIssueCard.setOnClickListener { showReportIssue() }

        viewModel.transaction.filterNotNull().observe(this) { tx ->
            transactionResultViewBinder.setTransactionIcon(R.drawable.check_animated)
            contentBinding.openExplorerCard.setOnClickListener { viewOnExplorer(tx) }
            contentBinding.taxCategoryLayout.setOnClickListener { viewOnTaxCategory() }
            binding.transactionCloseBtn.setOnClickListener {
                onTransactionDetailsDismiss()
            }
            contentBinding.reportIssueCard.setOnClickListener {
                showReportIssue()
            }

            viewModel.transactionMetadata.observe(this) {
                transactionResultViewBinder.setTransactionMetadata(it)
            }
            transactionResultViewBinder.setOnRescanTriggered { rescanBlockchain() }


            viewModel.transactionMetadata.observe(this) {
                transactionResultViewBinder.setTransactionMetadata(it)
            }

            viewModel.contact.observe(this) { profile ->
                finishInitialization(tx, profile)
            }
        }

        // Served from the SDK store (after the cutover, every send): bound again whenever the
        // detail, its fiat rate or its contact changes. Metadata (tax category, private memo) is
        // txid-keyed and works unchanged.
        viewModel.sdkTxSheet.filterNotNull().observe(this) { sheet ->
            bindSdkSheet(txId, sheet)
        }
        viewModel.transactionMetadata.observe(this) { metadata ->
            val detail = viewModel.sdkTxDetail.value ?: return@observe
            if (metadata.txId.toString().equals(detail.txIdDisplayHex, ignoreCase = true)) {
                transactionResultViewBinder.setTransactionMetadata(metadata)
            }
        }

        // A top-up's Platform-credits row on the dashj sheet, from the view model's one state
        // (the SDK sheet's comes with its sheet).
        viewModel.topUpCreditedState.observe(this) { paintDashjTopUpState() }
    }

    private fun bindSdkSheet(txId: Sha256Hash, sheet: TransactionResultViewModel.SdkTxSheet) {
        if (!sdkSheetBound) {
            // Once, as the dashj path does: a later icon (a gift card's) is not replaced.
            sdkSheetBound = true
            transactionResultViewBinder.setTransactionIcon(R.drawable.check_animated)
        }
        transactionResultViewBinder.bindSdkDetail(sheet.detail, sheet.contact, sheet.exchangeRate)
        // A top-up's Platform-credits row: the sheet carries its credited state, kept current.
        sheet.topUpCredited?.let { credited ->
            transactionResultViewBinder.setSdkTopUpState(viewModel.topUpError, credited)
        }
        transactionResultViewBinder.setPaymentMemo(
            intent.getStringExtra(EXTRA_PAYMENT_MEMO),
            intent.getStringExtra(EXTRA_PAYEE_VERIFIED_BY)
        )
        contentBinding.openExplorerCard.setOnClickListener {
            viewOnExplorerByTxId(sheet.detail.txIdDisplayHex)
        }
        contentBinding.taxCategoryLayout.setOnClickListener { viewOnTaxCategory() }
        contentBinding.reportIssueCard.setOnClickListener { showReportIssue() }
        contentBinding.addPrivateMemoBtn.setOnClickListener {
            PrivateMemoDialog().apply {
                arguments = bundleOf(PrivateMemoDialog.TX_ID_ARG to txId)
            }.show(supportFragmentManager, "private_memo")
        }
        binding.transactionCloseBtn.setOnClickListener { onTransactionDetailsDismiss() }
        transactionResultViewBinder.setOnRescanTriggered { rescanBlockchain() }
    }

    /**
     * A private payment to a username (MO-1248): the same success screen as a Core payment, bound
     * from [success] alone (no Core transaction, so nothing txid-keyed is offered). Close opens
     * the recipient's profile, where the payment is listed, and leaves when it is dismissed.
     */
    private fun showShieldedPayment(success: ShieldedPaymentSuccess) {
        val wallet = walletData.wallet
        if (wallet == null) {
            log.warn("no wallet loaded for the payment result, closing")
            finish()
            return
        }
        binding = ActivitySuccessfulTransactionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        contentBinding = TransactionResultContentBinding.bind(binding.container)
        transactionResultViewBinder = TransactionResultViewBinder(
            wallet,
            configuration.format.noCode(),
            contentBinding
        ) { }
        // The shield, not a Core send's check mark: the binder picks it for a shielded payment.
        transactionResultViewBinder.bindShieldedPaymentSuccess(success)
        binding.transactionCloseBtn.setOnClickListener {
            if (isFinishing || isDestroyed) return@setOnClickListener
            finishWhenUserSheetDismissed()
            DashPayUserBottomSheet.newInstance(
                DashPayProfile(
                    userId = success.recipientIdentityId,
                    username = success.username,
                    displayName = success.displayName.orEmpty()
                )
            ).show(this)
        }
    }

    private fun finishInitialization(tx: Transaction, dashPayProfile: DashPayProfile?) {
        initiateTransactionBinder(tx, dashPayProfile)
        val mainThreadExecutor = ContextCompat.getMainExecutor(walletApplication)
        tx.confidence.addEventListener(mainThreadExecutor, transactionResultViewBinder)
    }

    private fun viewOnExplorer(tx: Transaction) {
        viewOnExplorerByTxId(tx.txId.toString())
    }

    private fun viewOnExplorerByTxId(txId: String) {
        ComposeBottomSheet(R.style.PrimaryBackground) { dialog ->
            BlockExplorerSelectionView(viewModel.analytics) { explorer ->
                viewOnBlockExplorer(explorer, "tx/$txId")
                dialog.dismiss()
            }
        }.show(this)
    }

    /**
     * The dashj sheet's Platform-credits row: pending until the view model's state says credited,
     * so a state that cannot be read never shows credits that may not have landed.
     */
    private fun paintDashjTopUpState() {
        val tx = viewModel.transaction.value ?: return
        transactionResultViewBinder.setSentToReturn(
            tx.versionShort,
            tx.type,
            viewModel.topUpError,
            viewModel.topUpCreditedState.value == true
        )
    }

    private fun initiateTransactionBinder(tx: Transaction, dashPayProfile: DashPayProfile?) {
        val payeeName = intent.getStringExtra(EXTRA_PAYMENT_MEMO)
        val payeeVerifiedBy = intent.getStringExtra(EXTRA_PAYEE_VERIFIED_BY)
        transactionResultViewBinder.bind(tx, dashPayProfile, payeeName, payeeVerifiedBy)
        paintDashjTopUpState()
        binding.transactionCloseBtn.setOnClickListener {
            onTransactionDetailsDismiss()
        }
        contentBinding.reportIssueCard.setOnClickListener { showReportIssue() }
        contentBinding.taxCategoryLayout.setOnClickListener { viewOnTaxCategory()}
        contentBinding.openExplorerCard.setOnClickListener { viewOnExplorer(tx) }
        contentBinding.addPrivateMemoBtn.setOnClickListener {
            viewModel.transaction?.value?.txId?.let { hash ->
                PrivateMemoDialog().apply {
                    arguments = bundleOf(PrivateMemoDialog.TX_ID_ARG to hash)
                }.show(supportFragmentManager, "private_memo")
            }
        }

        transactionResultViewBinder.setTransactionIcon(R.drawable.check_animated)
        transactionResultViewBinder.setOnRescanTriggered { rescanBlockchain() }
    }

    private fun viewOnTaxCategory() {
        // this should eventually trigger the observer to update the view
        viewModel.toggleTaxCategory()
    }

    private fun showReportIssue() {
        ContactSupportDialogFragment.newInstance(
            getString(R.string.report_issue_dialog_title_issue),
            getString(R.string.report_issue_dialog_message_issue),
            contextualData = viewModel.transaction.toString()
        ).show(this)
    }

    private fun onTransactionDetailsDismiss() {
        if (isFinishing || isDestroyed) {
            log.warn("Activity is finishing or destroyed. Skipping dismiss actions.")
            return
        }

        when {
            intent.action == Intent.ACTION_VIEW || intent.action == SendCoinsActivity.ACTION_SEND_FROM_WALLET_URI -> {
                finish()
            }
            userData != null -> {
                // The sheet is hosted by this activity, so finishing right away would destroy
                // it too. Defer finish() until the sheet is dismissed, mirroring the old
                // finish() + DashPayUserActivity flow.
                finishWhenUserSheetDismissed()
                DashPayUserBottomSheet.newInstance(userData!!).show(this)
            }
            intent.getBooleanExtra(EXTRA_USER_AUTHORIZED_RESULT_EXTRA, false) -> {
                startActivity(MainActivity.createIntent(this))
            }
            else -> {
                startActivity(MainActivity.createIntent(this))
            }
        }
    }

    /**
     * Finish this host activity once the [DashPayUserBottomSheet] is genuinely dismissed.
     * [onFragmentDestroyed] also fires on configuration changes (e.g. rotation), when the sheet
     * is immediately recreated — finishing then would tear down the screen out from under the
     * user, so we skip that case via [isChangingConfigurations].
     */
    private fun finishWhenUserSheetDismissed() {
        pendingFinishOnSheetDismiss = true
        supportFragmentManager.registerFragmentLifecycleCallbacks(
            object : FragmentManager.FragmentLifecycleCallbacks() {
                override fun onFragmentDestroyed(fm: FragmentManager, fragment: Fragment) {
                    if (fragment is DashPayUserBottomSheet && !isChangingConfigurations) {
                        fm.unregisterFragmentLifecycleCallbacks(this)
                        pendingFinishOnSheetDismiss = false
                        finish()
                    }
                }
            },
            false
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Waiting for the wallet load: super saved the state this screen was created with.
        if (skippedWalletSetup) return
        outState.putBoolean(STATE_PENDING_FINISH, pendingFinishOnSheetDismiss)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (skippedWalletSetup) return // never created the view model or the binder

        // onCreateWithWallet() also returns before creating the binder when the intent has no tx
        // id; a private payment's result has no transaction (and no view model) to detach.
        if (::transactionResultViewBinder.isInitialized && !intent.hasExtra(EXTRA_SHIELDED_PAYMENT)) {
            viewModel.transaction.value?.confidence?.removeEventListener(transactionResultViewBinder)
        }
    }

    private fun rescanBlockchain() {
        AdaptiveDialog.create(
            null,
            getString(R.string.preferences_initiate_reset_title),
            getString(R.string.preferences_initiate_reset_dialog_message),
            getString(R.string.button_cancel),
            getString(R.string.preferences_initiate_reset_dialog_positive)
        ).show(this) {
            if (it == true) {
                log.info("manually initiated blockchain reset")
                viewModel.rescanBlockchain()
                finish()
            } else {
                viewModel.logEvent(AnalyticsConstants.Settings.RESCAN_BLOCKCHAIN_DISMISS)
            }
        }
    }
}
