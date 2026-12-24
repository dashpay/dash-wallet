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

package de.schildbach.wallet.ui.main

import android.app.AlertDialog
import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.view.View
import android.widget.Toast
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.ConcatAdapter
import de.schildbach.wallet.ui.CreateUsernameActivity
import de.schildbach.wallet.ui.LockScreenActivity
import de.schildbach.wallet.ui.dashpay.CreateIdentityService
import de.schildbach.wallet.ui.dashpay.HistoryHeaderAdapter
import de.schildbach.wallet.ui.dashpay.IdentityCreationStatusHolder
import de.schildbach.wallet.ui.dashpay.RetryStatusHint
import de.schildbach.wallet.ui.invite.InviteHandler
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.LoadState
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.data.InvitationValidationState
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation
import de.schildbach.wallet.service.platform.sdk.VOTE_STATE_UNAVAILABLE
import de.schildbach.wallet.service.platform.work.RestoreIdentityOperation
import de.schildbach.wallet.transactions.TxFilterUiState
import de.schildbach.wallet.ui.InviteHandlerViewModel
import de.schildbach.wallet.ui.PendingInvitation
import de.schildbach.wallet.ui.dashpay.user.DashPayUserBottomSheet
import de.schildbach.wallet.ui.registerLockScreenDeactivated
import de.schildbach.wallet.ui.transactions.TransactionDetailsDialogFragment
import de.schildbach.wallet.ui.transactions.TransactionGroupDetailsFragment
import de.schildbach.wallet.ui.transactions.TransactionRowView
import de.schildbach.wallet.ui.unregisterLockScreenDeactivated
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.WalletTransactionsFragmentBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.bitcoinj.core.Sha256Hash
import org.dash.wallet.common.data.ServiceName
import org.slf4j.LoggerFactory
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.observeOnDestroy
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.safeNavigate
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardDetailsDialog
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardOrderDetailsDialog
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.GiftCardViewModel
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
import de.schildbach.wallet.service.L1SyncUiStatus
import de.schildbach.wallet.service.platform.sdk.isShieldedActivityRowId
import de.schildbach.wallet.service.syncHeaderPercentLabel
import kotlinx.coroutines.flow.map

@AndroidEntryPoint
class WalletTransactionsFragment : Fragment(R.layout.wallet_transactions_fragment) {
    companion object {
        private const val HEADER_ITEM_TAG = "header"
        private val log = LoggerFactory.getLogger(WalletTransactionsFragment::class.java)
        private val TX_ID_REGEX = Regex("^[0-9a-fA-F]{64}$")
    }

    private var firstPageLoadStartTime: Long = 0L
    private var onViewCreatedTime: Long = 0L
    private var pendingManualRefresh: Boolean = false

    /**
     * Whether cacheAdapter is still the attached list adapter, and whether its last submitted
     * snapshot was non-empty. Tracked here and updated synchronously at the exact submission/
     * swap points, rather than read back from [CacheTransactionAdapter.currentList] —
     * ListAdapter.submitList() runs its diff on a background executor and posts the update back,
     * so currentList does not reflect a just-submitted list until that round-trip lands.
     */
    private var cacheAdapterAttached: Boolean = true
    private var cacheHasRows: Boolean = false

    /**
     * The live Pager's most recently observed refresh [LoadState], read by
     * [viewModel.isBuildingCache]'s observer so it can re-run [transactionsListPolicy] with
     * the same inputs loadStateFlow's collector uses, instead of guessing from a narrower
     * formula of its own. Starts at [LoadState.Loading]: the Pager has not settled yet.
     */
    private var lastRefreshState: LoadState = LoadState.Loading

    /**
     * One "still syncing" invite notice per launch. The provisional
     * NOT_SYNCED verdict can be re-reached on every sync-state emission,
     * and the notice is informational — repeating it would be a nag.
     */
    private var notSyncedInviteNoticeShown = false

    private val viewModel by activityViewModels<MainViewModel>()
    private val giftCardViewModel by activityViewModels<GiftCardViewModel>()
    private val binding by viewBinding(WalletTransactionsFragmentBinding::bind)
    private val inviteHandlerViewModel by activityViewModels<InviteHandlerViewModel>()

    val isHistoryEmpty: Boolean
        get() = (binding.walletTransactionsList.adapter?.itemCount ?: 0) == 0

    private lateinit var header: HistoryHeaderAdapter
    @Inject
    lateinit var identityRepository: IdentityRepository

    @Inject
    lateinit var transparentUsernameCreation: SdkTransparentUsernameCreation

    @Inject
    lateinit var identityCreationStatus: IdentityCreationStatusHolder

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        onViewCreatedTime = System.currentTimeMillis()
        log.info("STARTUP WalletTransactionsFragment.onViewCreated at {}", onViewCreatedTime)

        // This Fragment's VIEW (and with it cacheAdapter/concatAdapter/liveAdapter below) can be
        // recreated more than once on the same Fragment instance (e.g. a bottom-nav tab whose view
        // is torn down and rebuilt while the Fragment itself is retained). Reset the per-view
        // tracking fields here or a stale "already swapped to live" from a previous view survives
        // into the fresh ConcatAdapter(header, cacheAdapter) below and blocks the new swap forever.
        cacheAdapterAttached = true
        cacheHasRows = false
        lastRefreshState = LoadState.Loading

        val clickHandler = { rowView: HistoryRowView, _: Int, isProfileClick: Boolean ->
            viewLifecycleOwner.lifecycleScope.launch {
                if (rowView is TransactionRowView) {
                    if (isProfileClick && rowView.contact != null) {
                        DashPayUserBottomSheet.newInstance(rowView.contact).show(requireActivity())
                    } else if (isShieldedActivityRowId(rowView.id)) {
                        // A shielded-pool activity row ("shielded:<account>:<entry>"): no
                        // Core tx and never a txid — open the Platform activity detail
                        // instead of the txid / group-loader paths below.
                        viewModel.logEvent(AnalyticsConstants.Home.TRANSACTION_DETAILS)
                        TransactionDetailsDialogFragment.newInstance(activityRowId = rowView.id)
                            .show(requireActivity())
                    } else {
                        // For rows loaded from the display cache, txWrapper is null.
                        // Fall back to the live wrapper list so CoinJoin groups still open.
                        val txWrapper = rowView.txWrapper ?: viewModel.getTransactionWrapper(rowView.id)
                        val fragment = when {
                            txWrapper != null && txWrapper.transactions.size > 1 -> {
                                // Multi-tx group (CoinJoin) — open group detail.
                                viewModel.logEvent(AnalyticsConstants.Home.TRANSACTION_DETAILS)
                                TransactionGroupDetailsFragment(txWrapper)
                            }

                            txWrapper != null -> {
                                // Single-tx wrapper found in memory — open TX detail directly.
                                // TransactionGroupDetailsFragment is only for multi-tx groups,
                                // so route here instead.
                                if (ServiceName.isDashSpend(rowView.service)) {
                                    viewModel.logEvent(AnalyticsConstants.DashSpend.DETAILS_GIFT_CARD)
                                    val txId = rowView.id
                                    if (giftCardViewModel.getGiftCardCount(txId) > 1) {
                                        GiftCardOrderDetailsDialog.newInstance(txId)
                                    } else {
                                        GiftCardDetailsDialog.newInstance(txId)
                                    }
                                } else {
                                    viewModel.logEvent(AnalyticsConstants.Home.TRANSACTION_DETAILS)
                                    TransactionDetailsDialogFragment.newInstance(Sha256Hash.wrap(txWrapper.transactions.keys.first()))
                                }
                            }

                            ServiceName.isDashSpend(rowView.service) -> {
                                viewModel.logEvent(AnalyticsConstants.DashSpend.DETAILS_GIFT_CARD)
                                val txId = rowView.id
                                if (giftCardViewModel.getGiftCardCount(txId) > 1) {
                                    GiftCardOrderDetailsDialog.newInstance(txId)
                                } else {
                                    GiftCardDetailsDialog.newInstance(txId)
                                }
                            }

                            rowView.transactionAmount == 1 && TX_ID_REGEX.matches(rowView.id) -> {
                                // Individual transaction — rowId is a 64-char txId hex string.
                                // A CoinJoin group can also contain a single tx, but its
                                // rowId is a group id ("coinjoin_<date>"), not a hash —
                                // those fall through to the group loader below.
                                viewModel.logEvent(AnalyticsConstants.Home.TRANSACTION_DETAILS)
                                TransactionDetailsDialogFragment.newInstance(Sha256Hash.wrap(rowView.id))
                            }

                            else -> {
                                // Group row whose wrapper isn't loaded yet (lazy startup) —
                                // load it on demand so the user can still open the detail view.
                                viewLifecycleOwner.lifecycleScope.launch {
                                    val wrapper = viewModel.loadGroupWrapper(rowView.id)
                                    val activity = if (isAdded) activity else null
                                    if (wrapper != null && activity != null) {
                                        viewModel.logEvent(AnalyticsConstants.Home.TRANSACTION_DETAILS)
                                        if (wrapper.transactions.size == 1) {
                                            // Same routing as the in-memory path above: a group
                                            // of one opens the transaction detail directly.
                                            TransactionDetailsDialogFragment.newInstance(
                                                Sha256Hash.wrap(wrapper.transactions.keys.first())
                                            ).show(activity)
                                        } else {
                                            TransactionGroupDetailsFragment(wrapper).show(activity)
                                        }
                                    } else if (wrapper == null) {
                                        log.warn("group {} not found in cache — cannot open details", rowView.id)
                                    }
                                }
                                null  // fragment already shown inside the coroutine above
                            }
                        }

                        fragment?.show(requireActivity())
                    }
                }
            }
            Unit // don't return the job
        }

        // Long-press "History" title → offer to wipe and rebuild the transaction cache.
        binding.transactionListTitle.setOnLongClickListener {
            AdaptiveDialog.create(
                icon = null,
                negativeButtonText = getString(R.string.cancel),
                positiveButtonText = getString(R.string.history_refresh_dialog_confirm),
                title = getString(R.string.history_refresh_dialog_title),
                message = getString(R.string.history_refresh_dialog_message)
            ).show(requireActivity()) { result ->
                if (result == true) {
                    pendingManualRefresh = true
                    viewModel.forceRebuildTransactionCache()
                }
            }
            true // consume
        }

        // Cache adapter (plain ListAdapter) — shown immediately using pre-built rows from Room.
        // submitList() is a single background DiffUtil + one main-thread handler post: much faster
        // than PagingDataAdapter.submitData() which dispatches through 4+ coroutine contexts.
        val cacheAdapter = CacheTransactionAdapter(viewModel.balanceDashFormat, resources, true, clickHandler)
        // Live adapter (PagingDataAdapter) — activated after the wallet finishes loading.
        val liveAdapter = TransactionAdapter(viewModel.balanceDashFormat, resources, true, clickHandler)

        // Scroll to top when new live transactions arrive at the top of the list.
        // Register once per view; unregister on view destroy to avoid duplicate observers
        // across lifecycle STARTED/STOPPED transitions.
        val scrollObserver = object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                if (positionStart == 0) {
                    binding.walletTransactionsList.scrollToPosition(0)
                }
            }
        }
        liveAdapter.registerAdapterDataObserver(scrollObserver)
        viewLifecycleOwner.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                liveAdapter.unregisterAdapterDataObserver(scrollObserver)
            }
        })

        binding.transactionFilterBtn.setOnClickListener {
            TransactionsFilterDialog().show(requireActivity())
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.txFilterState.collect { updateFilterButtonLabel(it) }
            }
        }

        header = HistoryHeaderAdapter(
            requireContext().getSharedPreferences(
                HistoryHeaderAdapter.PREFS_FILE_NAME,
                Context.MODE_PRIVATE
            )
        )

        header.setOnIdentityRetryClicked { retryIdentityCreation(header) }
        header.setOnIdentityClicked { openIdentityCreation() }
        header.setOnJoinDashPayClicked { onJoinDashPayClicked() }
        header.setOnAcceptInviteCreateClicked { onAcceptInvite() }
        header.setOnAcceptInviteHideClicked { onHideInvite() }

        // Single ConcatAdapter kept for the entire Fragment lifetime.
        // We swap cacheAdapter ↔ liveAdapter inside it (removeAdapter / addAdapter) to avoid
        // the ConcatAdapterController "cannot find wrapper" crash that occurs when two separate
        // ConcatAdapter instances try to call onViewDetachedFromWindow on each other's ViewHolders.
        val concatAdapter = ConcatAdapter(header, cacheAdapter)

        binding.walletTransactionsList.setHasFixedSize(true)
        binding.walletTransactionsList.layoutManager = LinearLayoutManager(requireContext())
        binding.walletTransactionsList.adapter = concatAdapter

        // Log when cache items are actually inserted into the RecyclerView (after DiffUtil).
        cacheAdapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                if (firstPageLoadStartTime > 0L && cacheAdapter.itemCount > 0) {
                    log.info("STARTUP cache items visible: {}ms from onViewCreated, {}ms from submitList ({} items)",
                        System.currentTimeMillis() - onViewCreatedTime,
                        System.currentTimeMillis() - firstPageLoadStartTime,
                        cacheAdapter.itemCount)
                    firstPageLoadStartTime = -1L
                }
            }
        })

        // Applies the shared policy — the cache→live swap, then loading and empty visibility — from the
        // inputs last seen. Used by the loadStateFlow collector, the isBuildingCache observer and the
        // cache commit, so every caller applies the complete policy and rows that commit after the
        // observer's initial delivery clear the loading overlay instead of leaving it over history.
        fun applyListPolicy(building: Boolean) {
            val policy = transactionsListPolicy(
                cacheAdapterAttached = cacheAdapterAttached,
                cacheHasRows = cacheHasRows,
                refreshState = lastRefreshState,
                transactionsLoaded = viewModel.transactionsLoaded.value,
                isBuildingCache = building,
                liveItemCount = liveAdapter.itemCount,
                headerIsEmpty = header.isEmpty()
            )
            if (policy.swapToLive) {
                // Keeping one ConcatAdapter instance avoids the "cannot find wrapper"
                // crash from ConcatAdapterController, which two separate ConcatAdapter
                // instances trigger by calling onViewDetachedFromWindow on each other's
                // ViewHolders.
                log.info("STARTUP swapping to live adapter: {} items at {}",
                    liveAdapter.itemCount, System.currentTimeMillis())
                val lm = binding.walletTransactionsList.layoutManager as LinearLayoutManager
                val scrollState = lm.onSaveInstanceState()
                concatAdapter.removeAdapter(cacheAdapter)
                concatAdapter.addAdapter(liveAdapter)
                cacheAdapterAttached = false
                lm.onRestoreInstanceState(scrollState)
            }
            binding.loading.isVisible = policy.isLoading
            if (policy.isEmpty) showEmptyView() else showTransactionList()
        }

        // Fast cache path — ListAdapter.submitList() dispatches DiffUtil once on a background
        // thread, then posts a single update to the main thread.  No Paging3 coroutine chain.
        // Note: we collect ALL emissions (including emptyList) so that when the cache is
        // cleared on a blockchain reset, cacheAdapter is also cleared and cacheHasItems
        // becomes false — allowing showEmptyView() to fire correctly.
        val cacheOwner = viewLifecycleOwner
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.cachedRows.collect { rows ->
                // cacheHasRows is read by other collectors (loadStateFlow, isBuildingCache) to
                // decide whether rows are actually on screen. submitList()'s diff runs on a
                // background thread before the RecyclerView is updated, so setting the flag here
                // (rather than in the commit callback) could let one of those collectors see
                // cacheHasRows = true while the cache adapter still shows zero items.
                cacheAdapter.submitList(rows) {
                    // The diff commits on the main thread after this view may be gone (or replaced by a
                    // recreated one): touch neither the flags nor the binding then. The first commit on
                    // a recreated view runs synchronously while the lifecycle is still INITIALIZED.
                    if (cacheOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                        return@submitList
                    }
                    cacheHasRows = rows.isNotEmpty()
                    if (cacheAdapterAttached) applyListPolicy(viewModel.isBuildingCache.value)
                }
                // The startup snapshot can arrive after the live side has already taken over and
                // settled on its own (possibly empty) answer — cacheAdapterAttached excludes that
                // case so a late cache emission doesn't force showTransactionList() over a correctly
                // shown empty view.
                if (rows.isNotEmpty() && cacheAdapterAttached) {
                    log.info("STARTUP cache submitList: {} rows at {}", rows.size, System.currentTimeMillis())
                    if (firstPageLoadStartTime == 0L) {
                        firstPageLoadStartTime = System.currentTimeMillis()
                    }
                    showTransactionList()
                }
            }
        }

        val horizontalMargin = resources.getDimensionPixelOffset(R.dimen.default_horizontal_padding)
        val verticalMargin = resources.getDimensionPixelOffset(R.dimen.default_vertical_padding)
        binding.walletTransactionsList.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State
            ) {
                super.getItemOffsets(outRect, view, parent, state)
                outRect.left = horizontalMargin
                outRect.right = horizontalMargin

                if (view.tag == HEADER_ITEM_TAG) {
                    outRect.top = verticalMargin * 2
                }
            }
        })

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.syncStatus.map { it.isSynced }.distinctUntilChanged().collect { isSynced ->
                header.isSynced = isSynced
                // The Join DashPay tile only becomes eligible once the scan
                // finishes (HistoryHeaderAdapter.joinDashPayEligible), and the
                // adapter re-binds itself above. But on a wallet with no
                // displayed rows the whole list may currently be hidden behind
                // the "no transactions" view — a decision only re-taken on a
                // paging load-state emission, which may never arrive. Re-take
                // it here so the tile actually becomes visible on completion.
                if (!header.isEmpty()) {
                    showTransactionList()
                }
                inviteHandlerViewModel.pendingInvitation.value?.let { pending ->
                    // Re-drives the invite through validation on every sync-state
                    // change: an invite checked mid-scan gets the provisional
                    // NOT_SYNCED verdict, and this is what converts it to
                    // VALID/ALREADY_CLAIMED once the scan completes — the user
                    // never has to re-tap the link.
                    processInvitation(pending, revalidate = isSynced)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.syncStatus.collect { updateSyncState(it) }
        }

        // Collect live PagingData and submit to the live (PagingDataAdapter) adapter.
        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.transactions.collectLatest { pagingData ->
                log.info("STARTUP submitData called on thread={} at {}", Thread.currentThread().name, System.currentTimeMillis())
                liveAdapter.submitData(pagingData)
            }
        }

        // Handle loading/empty states via liveAdapter's loadStateFlow.
        // Also swaps the RecyclerView from cacheAdapter to liveAdapter once the live Pager has
        // a definitive answer.
        viewLifecycleOwner.lifecycleScope.launch {
            liveAdapter.loadStateFlow
                .distinctUntilChanged()
                .collectLatest { loadStates ->
                    lastRefreshState = loadStates.refresh
                    // Swap/loading/empty decision: see transactionsListPolicy's KDoc for why
                    // these particular inputs and this particular gating.
                    applyListPolicy(viewModel.isBuildingCache.value)

                    val isRefreshing = loadStates.refresh is LoadState.Loading
                    if (!isRefreshing && liveAdapter.itemCount > 0 && firstPageLoadStartTime > 0L) {
                        log.info("STARTUP first live items visible: {}ms from onViewCreated, {}ms from first-load-start ({} items)",
                            System.currentTimeMillis() - onViewCreatedTime,
                            System.currentTimeMillis() - firstPageLoadStartTime,
                            liveAdapter.itemCount)
                        firstPageLoadStartTime = -1L // prevent re-logging on subsequent invalidations
                    }
                }
        }

        // Show the "determining transaction history" overlay only when building the cache
        // from scratch (no rows displayed yet). If rows are already visible, suppress the
        // overlay so the existing list stays on screen during background rebuilds.
        viewModel.isBuildingCache.observe(viewLifecycleOwner) { building ->
            // Re-run the same policy loadStateFlow's collector uses (with its own spinner-only
            // formula this is the only other write site touching loading/empty-list visibility,
            // and it previously never called showEmptyView()/showTransactionList() at all) so a
            // rebuild that completes without a fresh loadStateFlow emission still lands on the
            // correct loading/empty state instead of leaving the screen at whatever that
            // emission last decided.
            applyListPolicy(building)
            if (!building && pendingManualRefresh) {
                pendingManualRefresh = false
                Toast.makeText(requireContext(), R.string.history_refresh_complete, Toast.LENGTH_SHORT).show()
            }
        }

        viewModel.blockchainIdentity.observe(viewLifecycleOwner) { identity ->
            if (identity != null) {
                (requireActivity() as? LockScreenActivity)?.imitateUserInteraction()
                header.blockchainIdentityData = identity
                // Same reason as the sync and canJoin observers below: the identity
                // record decides the processing/error/welcome tile AND the accept-
                // invitation row, so it can turn the header from empty to non-empty.
                // While the "no transactions" view is up the whole list — header
                // included — is hidden, and that decision is otherwise only re-taken
                // on a paging load-state emission, which a record change does not
                // produce. Without this a wallet showing no rows (a filter that
                // matches nothing, or a wallet with no history yet) renders the
                // creation tile into a hidden list.
                if (!header.isEmpty()) {
                    showTransactionList()
                }
            }
        }

        // The hello card greets the user by name, and the identity record's
        // username can be the DPNS-NORMALIZED label ("br1an-s21") rather than
        // the one they typed. The local profile keeps the human label (the
        // domain document's `.label`), so feed it in as the preferred display
        // form — see HistoryHeaderAdapter.helloCardUsername.
        viewModel.dashPayProfile.observe(viewLifecycleOwner) { profile ->
            header.profileUsername = profile?.username
        }

        // Transient retry-status hint on the identity processing tile —
        // why the current step is taking longer than usual (e.g. platform
        // consensus core height lagging a fresh funding tx; no IS lock
        // yet). Cleared by the service on success/fresh runs.
        identityCreationStatus.statusHint.observe(viewLifecycleOwner) { hint ->
            header.statusHint = when (hint) {
                RetryStatusHint.CORE_HEIGHT_LAG -> getString(R.string.identity_processing_network_catching_up)
                RetryStatusHint.WAITING_FOR_ISLOCK -> getString(R.string.identity_processing_waiting_confirmation)
                null -> null
            }
        }

        inviteHandlerViewModel.pendingInvitation.observe(viewLifecycleOwner) { pending ->
            val invitation = pending?.data
            val isSynced = viewModel.syncStatus.value.isSynced
            // No longer gated on isSynced: an invite that arrives mid-scan
            // must still get a verdict (the provisional NOT_SYNCED one) and
            // the accompanying notice, instead of silently doing nothing.
            if (pending != null) {
                processInvitation(pending)
            }
            header.invitation = invitation
            header.isSynced = isSynced
            if (invitation != null) {
                showTransactionList()
                header.canJoinDashPay = false
            }
        }

        viewModel.isAbleToCreateIdentity.observe(viewLifecycleOwner) { canJoinDashPay ->
            header.canJoinDashPay = canJoinDashPay && header.invitation == null
            // Same reason as the sync collector above: this flag can turn the
            // header from empty to non-empty while the "no transactions" view
            // is up, and that view's decision is not otherwise re-taken.
            if (!header.isEmpty()) {
                showTransactionList()
            }
        }

        val myListener = { onLockScreenDeactivated() }

        registerLockScreenDeactivated(myListener)

        viewLifecycleOwner.observeOnDestroy {
            binding.walletTransactionsList.adapter = null
            unregisterLockScreenDeactivated(myListener)
        }
    }

    private fun onLockScreenDeactivated() {
        lifecycleScope.launch {
            inviteHandlerViewModel.pendingInvitation.value?.let {
                // Delivers a verdict published while the lock screen was up
                // (withheld then; for the terminal ones this also discards the
                // invite — without it the invite stayed stored forever behind
                // a verdict nobody saw), or validates an invite that has none.
                // The lock screen is still reported as displayed while these
                // listeners run, so say explicitly that it is gone.
                processInvitation(it, lockScreenActive = { false })
            }
        }
    }

    private suspend fun processInvitation(
        pending: PendingInvitation,
        /**
         * Whether the lock screen is up — evaluated at DELIVERY time, after
         * any validation, not when the call starts: the user may unlock while
         * the validation runs.
         */
        lockScreenActive: () -> Boolean = { isLockScreenActive() },
        /**
         * Re-drive validation for an invite that only ever got the PROVISIONAL
         * NOT_SYNCED verdict. Set ONLY by the sync-state observer: validation
         * republishes the invitation, so re-validating off the invitation feed
         * itself would loop.
         */
        revalidate: Boolean = false
    ) {
        // NOT_SYNCED is a PROVISIONAL verdict, not a terminal one — the chain
        // was still catching up when the invite was checked. Unlike every
        // other state it must not latch, or the invite would never resolve.
        val state = pending.data.validationState
        val provisional = state == InvitationValidationState.NOT_SYNCED

        // InviteHandlerViewModel.validateInvitation() carries its own sync
        // gate and answers NOT_SYNCED while the chain is behind, so calling it
        // mid-sync is safe — and it is what lets the user hear something
        // instead of being left with silence.
        if ((state == null && pending.data.expired) || (provisional && revalidate)) {
            inviteHandlerViewModel.validateInvitation()
        }

        // Publication and delivery are separate: whichever caller can show UI
        // first delivers a definitive verdict, exactly once — no matter which
        // (possibly overlapping, possibly lock-screen-blocked) validation
        // published it. A settled invite arriving on the invitation feed thus
        // still gets its undelivered verdict shown.
        if (lockScreenActive()) return
        val current = inviteHandlerViewModel.pendingInvitation.value
        if (current?.data?.validationState == InvitationValidationState.NOT_SYNCED) {
            showNotSyncedNotice()
        }
        inviteHandlerViewModel.takeUndeliveredVerdict { !lockScreenActive() }
            ?.let { showInviteValidationDialog(it) }
    }

    /**
     * SAFETY NET, not the primary surface: the invite tile itself already
     * carries the "still syncing" text (accept_invitation_row.xml →
     * join_dashpay_wait, shown while HistoryHeaderAdapter.isSynced is false),
     * so a lightweight message is enough — no modal. Deliberately does NOT
     * clear the invite: it must survive so processInvitation can re-validate
     * it once the scan finishes. Shown once per launch so repeated sync-state
     * emissions cannot turn it into a nag.
     */
    private fun showNotSyncedNotice() {
        if (!notSyncedInviteNoticeShown) {
            notSyncedInviteNoticeShown = true
            Toast.makeText(
                requireContext(),
                R.string.invitation_not_synced_message,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private suspend fun showInviteValidationDialog(pending: PendingInvitation) {
        val invitation = pending.data
        when (invitation.validationState) {
            InvitationValidationState.INVALID -> {
                InviteHandler(
                    requireActivity(),
                    viewModel.analytics
                ).showInvalidInviteDialog(invitation.displayName)
                // remove invite — only if it was not replaced in the meantime
                inviteHandlerViewModel.clearInvitation(expectedGeneration = pending.generation)
            }

            InvitationValidationState.ALREADY_HAS_IDENTITY -> {
                // show dialog
                InviteHandler(requireActivity(), viewModel.analytics).showUsernameAlreadyDialog()
                // remove invite — only if it was not replaced in the meantime
                inviteHandlerViewModel.clearInvitation(expectedGeneration = pending.generation)
            }

            InvitationValidationState.ALREADY_HAS_REQUESTED_USERNAME -> {
                // show dialog
                InviteHandler(requireActivity(), viewModel.analytics).showContestedUsernameAlreadyDialog()
                // remove invite — only if it was not replaced in the meantime
                inviteHandlerViewModel.clearInvitation(expectedGeneration = pending.generation)
            }

            InvitationValidationState.VALID -> {

            }

            InvitationValidationState.ALREADY_CLAIMED -> {
                InviteHandler(requireActivity(), viewModel.analytics).showInviteAlreadyClaimedDialog(invitation)
                // remove invite — only if it was not replaced in the meantime
                inviteHandlerViewModel.clearInvitation(expectedGeneration = pending.generation)
            }

            InvitationValidationState.NONE -> {

            }

            else -> {}
        }
    }

    private fun onHideInvite() {
        lifecycleScope.launch {
            inviteHandlerViewModel.clearInvitation()
        }
    }

    private fun onAcceptInvite() {
        val invitation = inviteHandlerViewModel.pendingInvitation.value?.data ?: return
        val createUsernameActivityIntent = CreateUsernameActivity.createIntentFromInvite(
            requireContext(),
            invitation,
            inviteHandlerViewModel.fromOnboarding
        )
        startActivity(createUsernameActivityIntent)
    }

    /**
     * The single "Syncing N%" header — engine-agnostic (see L1SyncStatusService).
     *
     * Keyed on isFullySynced: the header must not disappear while the DashPay
     * tail is still running (contact sync, the account-build drain, the
     * coreHeight backfill), which on 11.10.86 lasted ~12 minutes past the
     * point the L1 scan reported 100%. The PERCENTAGE stays the L1 figure, so
     * that window reads "Syncing 100%" — still working, nearly done — rather
     * than claiming the wallet is ready.
     *
     * Once synced the header disappears, including on a scan bounded by a
     * wallet creation date: the home screen does not show "Synced from <date>".
     * The Network Monitor screen still shows that date (SR-22).
     */
    private fun updateSyncState(status: L1SyncUiStatus) {
        val isSynced = status.isFullySynced
        val percentLabel = syncHeaderPercentLabel(status)

        if (isSynced) {
            binding.syncing.isVisible = false
        } else {
            binding.syncing.isVisible = true
            var syncing = getString(R.string.syncing)

            if (percentLabel == null) {
                syncing += "…"
                binding.syncing.text = syncing
            } else {
                val str = SpannableStringBuilder("$syncing $percentLabel")
                val start = syncing.length + 1
                val end = str.length
                str.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start,
                    end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                binding.syncing.text = str
            }
        }
    }

    fun scrollToTop() {
        binding.walletTransactionsList.scrollToPosition(0)
    }

    /**
     * Names the active filter on the Filter button itself: "Filter" with everything
     * offered checked, "Filter: Received" with one category, "Filter (3)" with several.
     */
    private fun updateFilterButtonLabel(state: TxFilterUiState) {
        val selected = state.selectedOffered
        binding.transactionFilterBtn.text = when {
            state.allSelected -> getString(R.string.explore_filter)
            selected.size == 1 -> getString(R.string.filter_button_label, getString(selected.single().titleRes()))
            else -> getString(R.string.filter_button_label_count, selected.size)
        }
    }

    private fun showTransactionList() {
        binding.walletTransactionsEmpty.isVisible = false
        binding.walletTransactionsList.isVisible = true
    }

    private fun showEmptyView() {
        // Don't show "no transactions" text while the cache is being built — the loading
        // overlay covers this state and showing both at once is confusing.
        binding.walletTransactionsEmpty.isVisible =
            viewModel.transactionsLoaded.value && !viewModel.isBuildingCache.value
        binding.walletTransactionsList.isVisible = false
    }

    private fun retryIdentityCreation(header: HistoryHeaderAdapter) {
        viewModel.blockchainIdentity.value?.let { blockchainIdentityData ->
            viewModel.logEvent(AnalyticsConstants.UsersContacts.CREATE_USERNAME_TRYAGAIN)
            val route = identityRetryRoute(
                blockchainIdentityData.creationStateErrorMessage,
                blockchainIdentityData.restoring,
                blockchainIdentityData.usingInvite
            )
            // check to see if restoring or if an invite was used
            if (route == IdentityRetryRoute.NEW_NAME) {
                startActivity(CreateUsernameActivity.createIntentReuseTransaction(requireActivity(), blockchainIdentityData))
            } else if (route == IdentityRetryRoute.NAME_ONLY) {
                retryNameOnly(blockchainIdentityData)
            } else if (route == IdentityRetryRoute.RESTORE) {
                RestoreIdentityOperation(requireActivity().application)
                    .create(blockchainIdentityData.userId!!, true)
                    .enqueue()
            } else if (route == IdentityRetryRoute.LEGACY) {
                requireActivity().startService(
                    CreateIdentityService.createIntentForRetry(
                        requireActivity(),
                        false
                    )
                )
            } else {
                // handle errors from using an invite
                viewLifecycleOwner.lifecycleScope.launch {
                    val handler = InviteHandler(requireActivity(), viewModel.analytics)

                    if (handler.handleError(blockchainIdentityData, identityRepository)) {
                        header.blockchainIdentityData = null
                    } else {
                        requireActivity().startService(
                            CreateIdentityService.createIntentForRetryFromInvite(
                                requireActivity(),
                                false
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * Sends a name-only retry's error back into the name-only retry with the requested names on
     * record, after the cutover: never the restore worker, which would drop the replacement, nor
     * CreateIdentityService, which would reset the identity and fund it again. A name that did
     * land meanwhile is not submitted again there.
     */
    private fun retryNameOnly(blockchainIdentityData: BlockchainIdentityData) {
        val identityId = blockchainIdentityData.userId
        val username = blockchainIdentityData.username
        viewLifecycleOwner.lifecycleScope.launch {
            val accepted = identityId != null && username != null &&
                transparentUsernameCreation.retryNameForExistingIdentity(
                    identityId,
                    username,
                    blockchainIdentityData.usernameSecondary
                )
            if (!accepted && isAdded) {
                Toast.makeText(
                    requireContext(),
                    blockchainIdentityData.creationStateErrorMessage,
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openIdentityCreation() {
        viewModel.blockchainIdentity.value?.let { blockchainIdentityData ->
            if (blockchainIdentityData.creationStateErrorMessage != null) {
                val route = identityRetryRoute(
                    blockchainIdentityData.creationStateErrorMessage,
                    blockchainIdentityData.restoring,
                    blockchainIdentityData.usingInvite
                )
                if (route == IdentityRetryRoute.NEW_NAME) {
                    // same as the Try again action: the name was lost, the user picks a new one
                    startActivity(
                        CreateUsernameActivity.createIntentReuseTransaction(requireActivity(), blockchainIdentityData)
                    )
                } else if (route == IdentityRetryRoute.NAME_ONLY) {
                    retryNameOnly(blockchainIdentityData)
                } else if (blockchainIdentityData.restoring) {
                    // are we restoring?
                    RestoreIdentityOperation(requireActivity().application)
                        .create(blockchainIdentityData.userId!!, true)
                        .enqueue()
                } else {
                    when (
                        failedCreationCardAction(
                            blockchainIdentityData.creationState,
                            blockchainIdentityData.creationStateErrorMessage
                        )
                    ) {
                        // Nothing was learned about the name: run the step again, the way the
                        // retry icon does, and do not ask for a different name.
                        FailedCreationCardAction.RETRY -> retryIdentityCreation(header)
                        FailedCreationCardAction.NEW_NAME -> startActivity(
                            CreateUsernameActivity.createIntentReuseTransaction(
                                requireActivity(),
                                blockchainIdentityData
                            )
                        )
                        // we don't know what to do in this case? (not good)
                        FailedCreationCardAction.SHOW_ERROR -> Toast.makeText(
                            requireContext(),
                            blockchainIdentityData.creationStateErrorMessage,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } else if (blockchainIdentityData.creationState == IdentityCreationState.DONE) {
                safeNavigate(WalletFragmentDirections.homeToSearchUser())
                // hide "Hello Card" after first click
                viewModel.dismissUsernameCreatedCard()
            } else if (blockchainIdentityData.creationState == IdentityCreationState.VOTING &&
                !blockchainIdentityData.usernameSecondary.isNullOrEmpty()
            ) {
                // DUAL creation welcome card (instant secondary usable while
                // the contested primary is in voting): same first-click
                // behavior as DONE, but the dismissal persists via the
                // header's own pref — DONE_AND_DISMISS must not be written
                // while the state machine is at VOTING (it would kill the
                // More screen's voting tile).
                safeNavigate(WalletFragmentDirections.homeToSearchUser())
                header.dismissVotingDualHelloCard()
            } else {
                // not possible to get here?
            }
        }
    }

    private fun onJoinDashPayClicked() {
        viewModel.logEvent(AnalyticsConstants.UsersContacts.JOIN_DASHPAY)
        viewModel.joinDashPay()
    }
}

/** What a tap on the home tile does for an identity whose creation stopped with an error. */
internal enum class FailedCreationCardAction { RETRY, NEW_NAME, SHOW_ERROR }

/**
 * The tile-tap action for a creation that stopped at [creationState] with [errorMessage], once the
 * routes [identityRetryRoute] decides (a name-only retry, a restore) are ruled out. Pure,
 * host-testable.
 *
 * An error that begins with [VOTE_STATE_UNAVAILABLE] comes first: the vote state of the requested
 * name could not be read, so nothing says the name is gone. Asking for a new name there would send
 * the owner of a request that is registered and paid for to pick, and pay for, another one.
 */
internal fun failedCreationCardAction(
    creationState: IdentityCreationState,
    errorMessage: String?
): FailedCreationCardAction {
    if (errorMessage?.contains(VOTE_STATE_UNAVAILABLE) == true) {
        return FailedCreationCardAction.RETRY
    }
    val registeringAName = creationState == IdentityCreationState.USERNAME_REGISTERING ||
        creationState == IdentityCreationState.USERNAME_SECONDARY_REGISTERING
    val nameIsTaken = registeringAName && errorMessage != null && (
        errorMessage.contains("Document transitions with duplicate unique properties") ||
            errorMessage.contains("missing domain document for") ||
            errorMessage.contains("DuplicateUniqueIndexError") ||
            // The requested primary was lost to the pre-11.10.52 wrapper-adoption clobber
            // (S22): the user must re-enter it; the claimed-invite retry arm repairs the record.
            errorMessage.contains("primary username was lost")
        )
    // do we need this, cause the error could be due to a stale node
    val requestCheckFailed = creationState == IdentityCreationState.REQUESTED_NAME_CHECKING && (
        errorMessage?.contains("invalid quorum: quorum not found") != true ||
            errorMessage.contains("invalid peer certificate: certificate expired")
        )
    return if (nameIsTaken || requestCheckFailed) {
        FailedCreationCardAction.NEW_NAME
    } else {
        FailedCreationCardAction.SHOW_ERROR
    }
}

/** Where the home tile's retry sends an identity whose creation stopped with an error. */
internal enum class IdentityRetryRoute { NEW_NAME, NAME_ONLY, RESTORE, LEGACY, INVITE }

/** The route for [retryIdentityCreation] on the home tile. Pure, host-testable. */
internal fun identityRetryRoute(
    creationStateErrorMessage: String?,
    restoring: Boolean,
    usingInvite: Boolean
): IdentityRetryRoute = when {
    // the name is taken by someone else: retrying the same name cannot help, ask for a new one
    SdkTransparentUsernameCreation.isNameOnlyRetryError(creationStateErrorMessage) &&
        needsNewName(creationStateErrorMessage) -> IdentityRetryRoute.NEW_NAME
    SdkTransparentUsernameCreation.isNameOnlyRetryError(creationStateErrorMessage) -> IdentityRetryRoute.NAME_ONLY
    restoring -> IdentityRetryRoute.RESTORE
    !usingInvite -> IdentityRetryRoute.LEGACY
    else -> IdentityRetryRoute.INVITE
}

/**
 * The failure says the requested name is taken (a duplicate, or a contest it is not part of):
 * the user has to pick another name. Shared by the home tile's routing and the More screen;
 * "primary username was lost" is the pre-11.10.52 wrapper-adoption clobber (S22).
 */
internal fun needsNewName(errorMessage: String?): Boolean = errorMessage != null && (
    errorMessage.contains("Document transitions with duplicate unique properties") ||
        errorMessage.contains("DuplicateUniqueIndexError") ||
        errorMessage.contains("primary username was lost") ||
        errorMessage.contains("Document Contest for vote_poll ContestedDocumentResourceVotePoll") ||
        errorMessage.contains(Regex("does not have .* as a contender")) ||
        errorMessage.contains("missing domain document for ")
    )

/** [transactionsListPolicy]'s swap/loading/empty decision for the current loadStateFlow emission. */
internal data class TransactionsListPolicy(
    val swapToLive: Boolean,
    val isLoading: Boolean,
    val isEmpty: Boolean
)

/**
 * Pure cache→live handoff and loading/empty-view policy for the transaction history list, as a
 * function of the inputs that arrive independently in `WalletTransactionsFragment`: the cache
 * list's commit ([cacheHasRows]), the live Pager's settled state ([refreshState]), the
 * service-wide "live data source is authoritative" latch ([transactionsLoaded]), the cache
 * rebuild flag ([isBuildingCache]), the per-view attachment state ([cacheAdapterAttached]), the
 * live adapter's row count ([liveItemCount]) and whether the header is empty ([headerIsEmpty]).
 * Extracted so it can be host-unit-tested without a Fragment/Robolectric view harness.
 *
 * [swapToLive] fires as soon as the live (filter-aware) Pager has its first settled answer for
 * the current filter — whether that answer is some rows or none — while the cache adapter is
 * still attached. The unfiltered cache snapshot must not keep deciding what's on screen once the
 * live data is in, or a filter matching nothing would stay masked by the cache's stale content.
 * It is gated on [transactionsLoaded] instead of a per-view "seen Loading" latch: that latch is
 * reset per view, but a late subscriber to the singleton service's `cachedIn()` Pager (e.g. this
 * view recreated after a bottom-nav tab swap, once the Pager has already settled once) gets a
 * synthesized catch-up `Insert.Refresh` carrying the current settled LoadStates and never replays
 * the historical Loading transition, so the latch could never flip and the swap would never fire.
 * [transactionsLoaded] is flipped exactly when the service's data source becomes authoritative
 * and is not reset per view, so a late subscriber reads the right value immediately. The service
 * emits nothing while its data source is still Empty, so a `NotLoading` refresh here always comes
 * from a settled Room generation, never a startup placeholder.
 *
 * [isLoading] and [isEmpty] both treat the cache as already detached in the same evaluation that
 * [swapToLive] fires, mirroring the Fragment applying the swap before it re-reads
 * `cacheAdapterAttached` — otherwise a filter settling empty on a cache that still has rows would
 * report neither loading nor empty for one extra emission.
 */
internal fun transactionsListPolicy(
    cacheAdapterAttached: Boolean,
    cacheHasRows: Boolean,
    refreshState: LoadState,
    transactionsLoaded: Boolean,
    isBuildingCache: Boolean,
    liveItemCount: Int,
    headerIsEmpty: Boolean
): TransactionsListPolicy {
    val swapToLive = cacheAdapterAttached && refreshState is LoadState.NotLoading && transactionsLoaded
    val cacheHasItems = cacheAdapterAttached && !swapToLive && cacheHasRows
    val isRefreshing = refreshState is LoadState.Loading
    // Only show the loading spinner/overlay when there's nothing to display yet.
    val isLoading = (isRefreshing || isBuildingCache) && liveItemCount == 0 && !cacheHasItems
    val isEmpty = transactionsLoaded &&
        refreshState is LoadState.NotLoading &&
        liveItemCount == 0 &&
        !cacheHasItems &&
        headerIsEmpty
    return TransactionsListPolicy(swapToLive, isLoading, isEmpty)
}
