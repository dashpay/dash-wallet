/*
 * Copyright (c) 2023. Dash Core Group.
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

import android.content.DialogInterface
import android.os.Bundle
import android.widget.Toast
import android.view.View
import androidx.core.content.ContextCompat
import de.schildbach.wallet.database.entity.DashPayProfile
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.ui.TransactionResultViewModel
import de.schildbach.wallet.ui.TransactionResultViewModel.RemovalOutcome
import de.schildbach.wallet.ui.compose_views.ComposeBottomSheet
import de.schildbach.wallet.ui.dashpay.transactions.PrivateMemoDialog
import de.schildbach.wallet.ui.dashpay.user.DashPayUserBottomSheet
import de.schildbach.wallet.ui.more.ContactSupportDialogFragment
import de.schildbach.wallet.ui.util.viewOnBlockExplorer
import de.schildbach.wallet.util.toTxId
import org.dash.wallet.common.UserInteractionAwareCallback
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.TransactionDetailsDialogBinding
import de.schildbach.wallet_test.databinding.TransactionResultContentBinding
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.Status
import org.dash.wallet.common.data.entity.SwapOrder
import org.dash.wallet.common.util.openCustomTab
import org.dash.wallet.integrations.maya.ui.MayaConvertResultStateMapper
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.dialogs.OffsetDialogFragment
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.observe
import org.slf4j.LoggerFactory
import javax.inject.Inject

/**
 * @author Samuel Barbosa
 */
@AndroidEntryPoint
class TransactionDetailsDialogFragment : OffsetDialogFragment(R.layout.transaction_details_dialog) {

    private val log = LoggerFactory.getLogger(javaClass.simpleName)
    private val txId by lazy {
        if (arguments?.get(TX_ID) is Sha256Hash) {
            arguments?.get(TX_ID) as Sha256Hash
        } else {
            Sha256Hash.wrap(arguments?.get(TX_ID) as String)
        }
    }
    private val binding by viewBinding(TransactionDetailsDialogBinding::bind)
    private lateinit var contentBinding: TransactionResultContentBinding
    private lateinit var transactionResultViewBinder: TransactionResultViewBinder
    /** The top-up credited-state lookup in flight, superseded by the next `topups` change. */
    private var topUpLookup: kotlinx.coroutines.Job? = null
    private val viewModel: TransactionResultViewModel by viewModels()

    @Inject lateinit var configuration: Configuration
    @Inject lateinit var packageInfoProvider: PackageInfoProvider
    @Inject lateinit var walletApplication: WalletApplication
    @Inject lateinit var dashPayProfileDao: DashPayProfileDao

    override val backgroundStyle = R.style.PrimaryBackground
    override val forceExpand = true

    companion object {

        const val TX_ID = "tx_id"

        /** A shielded-activity history row id (`shielded:…`); never a txid. */
        const val ACTIVITY_ROW_ID = "activity_row_id"

        @JvmStatic
        @JvmOverloads
        fun newInstance(txId: Sha256Hash? = null, activityRowId: String? = null): TransactionDetailsDialogFragment {
            val fragment = TransactionDetailsDialogFragment()

            if (activityRowId != null) {
                fragment.arguments = bundleOf(ACTIVITY_ROW_ID to activityRowId)
            } else if (txId != null) {
                fragment.arguments = bundleOf(TX_ID to txId)
            }
            return fragment
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        contentBinding = TransactionResultContentBinding.bind(binding.transactionResultContainer)
        transactionResultViewBinder = TransactionResultViewBinder(
            viewModel.wallet!!,
            viewModel.dashFormat,
            contentBinding
        ) {
            DashPayUserBottomSheet.newInstance(it).show(requireActivity())
            dismissAllowingStateLoss()
        }

        // A shielded-pool activity row has no transaction: bind the Platform
        // activity detail and skip every txid-keyed path below.
        val activityRowId = arguments?.getString(ACTIVITY_ROW_ID)
        if (activityRowId != null) {
            bindPlatformActivity(activityRowId)
            return
        }

        viewModel.init(txId)
        contentBinding.removeTransactionCard.setOnClickListener { confirmRemoval() }
        viewModel.removalState.observe(viewLifecycleOwner) { state ->
            contentBinding.removeTransactionCard.isVisible = state.offered || state.inProgress
            contentBinding.removeTransactionCard.isEnabled = !state.inProgress
            contentBinding.removeTransaction.setText(
                when {
                    state.checking -> R.string.transaction_remove_checking
                    state.removing -> R.string.transaction_remove_removing
                    else -> R.string.transaction_remove_not_on_network
                }
            )
            state.result?.let { result ->
                viewModel.removalResultShown()
                showRemovalResult(result)
            }
        }
        viewModel.transaction.filterNotNull().observe(viewLifecycleOwner) { tx ->
            // the transactionResultViewBinder.bind is called later

            viewModel.transactionIcon.observe(this) {
                transactionResultViewBinder.setTransactionIcon(it)
            }

            viewModel.merchantName.observe(this) {
                transactionResultViewBinder.setCustomTitle(getString(R.string.gift_card_tx_title, it))
                transactionResultViewBinder.setMerchantName(it)
            }

            viewModel.swapOrder.observe(this) { swapOrder ->
                if (swapOrder != null) {
                    transactionResultViewBinder.setTransactionIcon(R.drawable.ic_convert_circle)
                    showProviderExplorer(swapOrder)
                }
            }

            viewModel.transactionMetadata.observe(this) { metadata ->
                // Compare via the neutral TxId. Step A changed
                // TransactionMetadata.txId from dashj Sha256Hash to the neutral
                // TxId, so the old `tx.txId == metadata.txId` compares two
                // unrelated types and is ALWAYS false — which silently stopped
                // setTransactionMetadata from ever running (tax category stuck
                // on "Loading"). toTxId() puts both sides in the same type.
                if (metadata != null && tx.txId.toTxId() == metadata.txId) {
                    transactionResultViewBinder.setTransactionMetadata(metadata)
                }
            }

            viewModel.contact.observe(this) { profile ->
                finishInitialization(tx, profile)
            }
            transactionResultViewBinder.setOnRescanTriggered { rescanBlockchain() }
        }

        transactionResultViewBinder.setOnRescanTriggered { rescanBlockchain() }

        // Served from the SDK store (after the cutover, every transaction it holds): bound again
        // whenever the detail, its fiat rate or its contact changes. Metadata (tax category,
        // private memo, gift-card icon) is txid-keyed and works unchanged.
        viewModel.sdkTxSheet.filterNotNull().observe(viewLifecycleOwner) { sheet ->
            bindSdkSheet(sheet)
        }
        viewModel.transactionMetadata.observe(viewLifecycleOwner) { metadata ->
            val detail = viewModel.sdkTxDetail.value ?: return@observe
            if (metadata.txId.toString().equals(detail.txIdDisplayHex, ignoreCase = true)) {
                transactionResultViewBinder.setTransactionMetadata(metadata)
            }
        }
        viewModel.transactionIcon.observe(viewLifecycleOwner) {
            if (viewModel.sdkTxDetail.value != null) transactionResultViewBinder.setTransactionIcon(it)
        }
        viewModel.merchantName.observe(viewLifecycleOwner) {
            if (viewModel.sdkTxDetail.value != null) {
                transactionResultViewBinder.setCustomTitle(getString(R.string.gift_card_tx_title, it))
                transactionResultViewBinder.setMerchantName(it)
            }
        }
        viewModel.swapOrder.observe(viewLifecycleOwner) { swapOrder ->
            if (swapOrder != null && viewModel.sdkTxDetail.value != null) {
                transactionResultViewBinder.setTransactionIcon(R.drawable.ic_convert_circle)
                showProviderExplorer(swapOrder)
            }
        }

        viewModel.topUpStatus(txId).observe(this) { _ ->
            // One lookup at a time: an older one finishing last must not put back a stale state.
            topUpLookup?.cancel()
            topUpLookup = lifecycleScope.launch {
                // A legacy top-up's `topups` row, or the SDK's recovery queue for an SDK top-up
                // (lock still queued = pending, gone = credited): see topUpCredited.
                // A state that cannot be told repaints nothing: the one shown stays.
                viewModel.topUpComplete = viewModel.topUpCredited(txId) ?: return@launch
                val tx = viewModel.transaction.value
                if (tx != null) {
                    transactionResultViewBinder.setSentToReturn(
                        tx.versionShort,
                        tx.type,
                        viewModel.topUpError,
                        viewModel.topUpComplete
                    )
                } else {
                    // The SDK sheet's Platform-credits row (applied when it is bound): a legacy
                    // top-up's own row decides it, as on the dashj path.
                    transactionResultViewBinder.setSdkTopUpState(viewModel.topUpError, viewModel.topUpComplete)
                }
            }
        }
    }

    private fun bindSdkSheet(sheet: TransactionResultViewModel.SdkTxSheet) {
        transactionResultViewBinder.bindSdkDetail(sheet.detail, sheet.contact, sheet.exchangeRate)
        // A top-up's Platform-credits row: the sheet carries its credited state, kept current.
        sheet.topUpCredited?.let { credited ->
            transactionResultViewBinder.setSdkTopUpState(viewModel.topUpError, credited)
        }
        contentBinding.openExplorerCard.setOnClickListener { viewOnBlockExplorer() }
        contentBinding.reportIssueCard.setOnClickListener { showReportIssue() }
        contentBinding.taxCategoryLayout.setOnClickListener { viewOnTaxCategory() }
        contentBinding.addPrivateMemoBtn.setOnClickListener {
            PrivateMemoDialog().apply {
                arguments = bundleOf(PrivateMemoDialog.TX_ID_ARG to txId)
            }.show(requireActivity().supportFragmentManager, "private_memo")
        }
        dialog?.window?.let { window ->
            if (window.callback !is UserInteractionAwareCallback) {
                window.callback = UserInteractionAwareCallback(window.callback, requireActivity())
            }
        }
    }

    private fun bindPlatformActivity(activityRowId: String) {
        viewModel.loadPlatformActivity(activityRowId)
        viewModel.platformActivityDetail.filterNotNull().observe(viewLifecycleOwner) { detail ->
            transactionResultViewBinder.bindPlatformActivityDetail(detail)
        }
        viewModel.platformActivityRate.observe(viewLifecycleOwner) { rate ->
            transactionResultViewBinder.setPlatformActivityRate(rate)
        }
        viewModel.platformActivityLoadFailed.observe(viewLifecycleOwner) { failed ->
            if (failed) {
                Toast.makeText(requireContext(), R.string.transaction_details_activity_unavailable, Toast.LENGTH_SHORT)
                    .show()
                dismissAllowingStateLoss()
            }
        }
        dialog?.window?.let { window ->
            window.callback = UserInteractionAwareCallback(window.callback, requireActivity())
        }
    }

    private fun finishInitialization(tx: Transaction, dashPayProfile: DashPayProfile?) {
        initiateTransactionBinder(tx, dashPayProfile)
        val mainThreadExecutor = ContextCompat.getMainExecutor(walletApplication)
        tx.confidence.addEventListener(mainThreadExecutor, transactionResultViewBinder)
    }

    private fun initiateTransactionBinder(tx: Transaction, dashPayProfile: DashPayProfile?) {
        contentBinding = TransactionResultContentBinding.bind(binding.transactionResultContainer)
        transactionResultViewBinder.bind(tx, dashPayProfile)
        contentBinding.openExplorerCard.setOnClickListener { viewOnBlockExplorer() }
        contentBinding.reportIssueCard.setOnClickListener { showReportIssue() }
        contentBinding.taxCategoryLayout.setOnClickListener { viewOnTaxCategory() }
        contentBinding.addPrivateMemoBtn.setOnClickListener {
            viewModel.transaction.value?.txId?.let { hash ->
                PrivateMemoDialog().apply {
                    arguments = bundleOf(PrivateMemoDialog.TX_ID_ARG to hash)
                }.show(requireActivity().supportFragmentManager, "private_memo")
            }
        }
        dialog?.window!!.callback = UserInteractionAwareCallback(dialog?.window!!.callback, requireActivity())
    }

    private fun showReportIssue() {
        ContactSupportDialogFragment.newInstance(
            getString(R.string.report_issue_dialog_title_issue),
            getString(R.string.report_issue_dialog_message_issue),
            contextualData = viewModel.transaction.toString()
        ).show(requireActivity())
    }

    /**
     * Swap transactions get a second explorer button, in the same format as "View on
     * block explorer", linking to the swap provider's tracker (MayaChain scan or the
     * NEAR Intents explorer, picked by the order's route).
     */
    private fun showProviderExplorer(swapOrder: SwapOrder) {
        val spec = MayaConvertResultStateMapper.explorerFor(
            swapOrder.provider,
            swapOrder.txId.toString(),
            swapOrder.depositAddress,
            // Only the native Maya backend persists orders without a route name; a
            // provider-less SwapKit order gets no link rather than a guessed one.
            emptyRouteIsMaya = swapOrder.service == ServiceName.Maya
        ) ?: return

        contentBinding.viewOnProviderExplorer.setText(spec.linkTextRes)
        contentBinding.openProviderExplorerCard.isVisible = true
        contentBinding.openProviderExplorerCard.setOnClickListener {
            imitateUserInteraction()
            val url = spec.urlArg?.let { getString(spec.urlRes, it) } ?: getString(spec.urlRes)
            requireActivity().openCustomTab(url)
        }
    }

    private fun viewOnBlockExplorer() {
        imitateUserInteraction()
        // The txid argument serves both sources (dashj tx or SDK-only detail).
        if (viewModel.transaction.value != null || viewModel.sdkTxDetail.value != null) {
            ComposeBottomSheet(R.style.PrimaryBackground) { dialog ->
                BlockExplorerSelectionView(viewModel.analytics) { explorer ->
                    requireActivity().viewOnBlockExplorer(explorer, "tx/$txId")
                    dialog.dismiss()
                }
            }.show(requireActivity())
        }
    }

    private fun viewOnTaxCategory() {
        // this should eventually trigger the observer to update the view
        viewModel.toggleTaxCategory()
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        viewModel.transaction.value?.confidence?.removeEventListener(transactionResultViewBinder)
    }

    private fun imitateUserInteraction() {
        requireActivity().onUserInteraction()
    }

    private fun confirmRemoval() {
        AdaptiveDialog.create(
            null,
            getString(R.string.transaction_remove_confirm_title),
            getString(R.string.transaction_remove_confirm_message),
            getString(R.string.button_cancel),
            getString(R.string.transaction_remove_confirm_button)
        ).show(requireActivity()) { confirmed ->
            if (confirmed == true) {
                viewModel.requestRemoval()
            }
        }
    }

    private fun showRemovalResult(result: TransactionResultViewModel.RemovalOutcome) {
        val activity = requireActivity()
        val (title, message) = when (result) {
            RemovalOutcome.REMOVED -> R.string.transaction_remove_done_title to R.string.transaction_remove_done_message
            RemovalOutcome.FINISHING -> R.string.transaction_remove_finishing_title to R.string.transaction_remove_finishing
            RemovalOutcome.KEPT -> R.string.transaction_remove_failed_title to R.string.transaction_remove_kept
            RemovalOutcome.ON_NETWORK -> R.string.transaction_remove_failed_title to R.string.transaction_remove_on_network
            RemovalOutcome.EXPLORER_UNAVAILABLE ->
                R.string.transaction_remove_failed_title to R.string.transaction_remove_explorer_unavailable
            RemovalOutcome.NOT_ELIGIBLE -> R.string.transaction_remove_failed_title to R.string.transaction_remove_not_eligible
            RemovalOutcome.FAILED -> R.string.transaction_remove_failed_title to R.string.transaction_remove_failed
        }
        AdaptiveDialog.create(null, getString(title), getString(message), getString(R.string.button_close)).show(activity) {
            // The transaction is gone (or going): this sheet shows nothing that is still true.
            if (result == RemovalOutcome.REMOVED || result == RemovalOutcome.FINISHING) {
                dismissAllowingStateLoss()
            }
        }
    }

    private fun rescanBlockchain() {
        AdaptiveDialog.create(
            null,
            getString(R.string.preferences_initiate_reset_title),
            getString(R.string.preferences_initiate_reset_dialog_message),
            getString(R.string.button_cancel),
            getString(R.string.preferences_initiate_reset_dialog_positive)
        ).show(requireActivity()) {
            if (it == true) {
                log.info("manually initiated blockchain reset")
                viewModel.rescanBlockchain()
                dismiss()
            } else {
                viewModel.logEvent(AnalyticsConstants.Settings.RESCAN_BLOCKCHAIN_DISMISS)
            }
        }
    }
}
