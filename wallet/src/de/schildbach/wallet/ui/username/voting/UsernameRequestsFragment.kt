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

package de.schildbach.wallet.ui.username.voting

import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import dagger.hilt.android.AndroidEntryPoint
import de.schildbach.wallet.database.entity.UsernameRequest
import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.livedata.Status
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import de.schildbach.wallet.ui.dashpay.work.BroadcastUsernameVotesWorker
import de.schildbach.wallet.ui.username.adapters.UsernameRequestGroupAdapter
import de.schildbach.wallet.ui.username.adapters.UsernameRequestGroupView
import de.schildbach.wallet.ui.username.adapters.UsernameRequestRowView
import de.schildbach.wallet.ui.username.utils.votingViewModels
import de.schildbach.wallet_test.R
import de.schildbach.wallet_test.databinding.FragmentUsernameRequestsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.KeyboardUtil
import org.dash.wallet.common.util.getStringArrayOrDefault
import org.dash.wallet.common.util.observe
import org.dash.wallet.common.util.safeNavigate
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.ZoneId

@AndroidEntryPoint
class UsernameRequestsFragment : Fragment(R.layout.fragment_username_requests) {
    companion object {
        private val log = LoggerFactory.getLogger(UsernameRequestsFragment::class.java)
    }
    private val viewModel by votingViewModels<UsernameRequestsViewModel>()
    private val binding by viewBinding(FragmentUsernameRequestsBinding::bind)
    private var itemList = listOf<UsernameRequestGroupView>()
    private lateinit var keyboardUtil: KeyboardUtil
    private var isShowingFirstTimeDialog = false
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = this.binding
        // TODO: remove when development is complete
//        binding.toolbar.setOnClickListener {
//            viewModel.prepopulateList()
//        }

        binding.toolbar.setNavigationOnClickListener { findNavController().popBackStack() }
        binding.filterBtn.setOnClickListener {
            safeNavigate(UsernameRequestsFragmentDirections.requestsToFilters())
        }
        val adapter = UsernameRequestGroupAdapter(
            { request ->
                lifecycleScope.launch {
                    if (request.requestId != "") {
                        viewModel.logEvent(AnalyticsConstants.UsernameVoting.DETAILS)
                        val votingStartDate = withContext(Dispatchers.IO) {
                            viewModel.getVotingStartDate(request.normalizedLabel)
                        }
                        safeNavigate(UsernameRequestsFragmentDirections.requestsToDetails(request.requestId, votingStartDate))
                    } else {
                        performVote(request)
                    }
                }
            },
            { request -> performVote(request) }
        )
        binding.requestGroups.adapter = adapter

        binding.search.setOnFocusChangeListener { _, isFocused ->
            if (isFocused) {
                binding.mainScroll.viewTreeObserver.addOnGlobalLayoutListener(
                    object : ViewTreeObserver.OnGlobalLayoutListener {
                        override fun onGlobalLayout() {
                            binding.mainScroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                            binding.mainScroll.smoothScrollBy(
                                0,
                                resources.getDimensionPixelOffset(R.dimen.username_search_focused_scroll)
                            )
                        }
                    }
                )
            }
        }
        binding.search.doOnTextChanged { text, _, _, _ ->
            binding.clearBtn.isVisible = !text.isNullOrEmpty()
            adapter.submitList(filterByQuery(itemList, text.toString()))
        }
        binding.clearBtn.setOnClickListener { binding.search.text.clear() }
        binding.appliedFiltersPanel.setOnClickListener {
            safeNavigate(UsernameRequestsFragmentDirections.requestsToFilters())
        }

        binding.quickVoteButton.setOnClickListener {
            QuickVoteDialogFragment().show(requireActivity())
        }

        keyboardUtil = KeyboardUtil(requireActivity().window, binding.root)
        keyboardUtil.setOnKeyboardShownChanged { isShown ->
            binding.appliedFiltersPanel.isVisible = !viewModel.filterState.value.isDefault() && !isShown
        }

        viewModel.uiState.observe(viewLifecycleOwner) { state ->
            if (state.showFirstTimeInfo) {
                showFirstTimeInfo()
            }

            setState(state.filteredUsernameRequests)
            setList(adapter, state.filteredUsernameRequests)
        }

        viewModel.filterState.observe(viewLifecycleOwner) { state ->
            val isDefault = state.isDefault()
            binding.appliedFiltersPanel.isVisible = !isDefault && !keyboardUtil.isKeyboardShown
            val typeOptionNames = requireContext().getStringArrayOrDefault(
                R.array.usernames_type_options,
                UsernameTypeOption.entries.size
            )
            binding.filterTitle.text = typeOptionNames[state.typeOption.ordinal]

            if (!isDefault) {
                populateAppliedFilters(state)
            }
        }

        // currentWorkId is updated before a vote is broadcasts
        // this block will then create an observer for that vote
        viewModel.currentWorkId.observe(viewLifecycleOwner) {
            if (it.isNotEmpty()) {
                val liveData = viewModel.voteObserver(it)
                liveData.observe(viewLifecycleOwner) { resource ->
                    // show vote info dialogs and toasts
                    log.info("current work id: {}: {}", it, resource)
                    try {
                        val outputData = resource.data?.outputData
                        val normalizedLabels =
                            outputData?.getStringArray(BroadcastUsernameVotesWorker.KEY_NORMALIZED_LABELS)?.toList()
                        val usernames =
                            outputData?.getStringArray(BroadcastUsernameVotesWorker.KEY_LABELS)?.toList()
                        val votes =
                            outputData?.getStringArray(BroadcastUsernameVotesWorker.KEY_VOTE_CHOICES)?.toList()
                        val isQuickVoting = outputData?.getBoolean(BroadcastUsernameVotesWorker.KEY_QUICK_VOTING, false) ?: false
                        when (resource.status) {
                            Status.LOADING -> {
                                log.info("  loading: {}", outputData)
                            }

                            Status.SUCCESS -> {
                                log.info("  success: {}", outputData)
                                showVoteIndicator(votes.orEmpty(), usernames.orEmpty(), resource.status, isQuickVoting)
                                refreshVotedRequests(normalizedLabels, isQuickVoting)
                            }

                            Status.ERROR -> {
                                log.info("  error: {}", outputData)
                                showVoteIndicator(votes.orEmpty(), usernames.orEmpty(), resource.status, isQuickVoting)
                                // A failed batch can still have written vote rows: the votes that
                                // landed beside the one that failed, or a vote Platform reported
                                // as already cast. The next tap picks approve or cancel from
                                // those rows, so the list must show them too, or it would offer
                                // "approve" and send the cancellation.
                                refreshVotedRequests(normalizedLabels, isQuickVoting)
                            }

                            Status.CANCELED -> {
                                log.info("  error: {}", outputData)
                            }
                        }
                    } catch (e: Exception) {
                        log.error("error processing vote information", e)
                    }
                    if (resource.status == Status.SUCCESS) {
                        // remove all observer
                        liveData.removeObservers(viewLifecycleOwner)
                    }
                }
            }
        }
    }

    /** Re-reads the approval shown for the names of a finished batch from the vote rows. */
    private fun refreshVotedRequests(normalizedLabels: List<String>?, isQuickVoting: Boolean) {
        if (!isQuickVoting) {
            normalizedLabels?.firstOrNull()?.let {
                viewModel.updateUsernameRequestWithVotes(it)
            }
        } else {
            viewModel.updateUsernameRequestsWithVotes()
        }
    }

    private fun performVote(request: UsernameRequest) {
        lifecycleScope.launch {
            // handle voting
            val blockVote = request.requestId == ""
            val usernameVotes = viewModel.getVotes(request.username)
            when {
                (usernameVotes.size == UsernameVote.MAX_VOTES - 1) -> {
                    if (AdaptiveDialog.create(
                            icon = null,
                            getString(R.string.username_vote_one_left),
                            getString(R.string.username_vote_one_left_message, UsernameVote.MAX_VOTES - 1),
                            getString(R.string.cancel),
                            getString(R.string.button_ok)
                        ).showAsync(requireActivity()) == true
                    ) {
                        if (blockVote) {
                            doBlockVote(request)
                        } else {
                            doVote(request)
                        }
                    }
                }

                usernameVotes.size == UsernameVote.MAX_VOTES -> {
                    AdaptiveDialog.create(
                        icon = null,
                        getString(R.string.username_vote_none_left),
                        getString(R.string.username_vote_none_left_message, UsernameVote.MAX_VOTES),
                        getString(R.string.button_ok)
                    ).show(requireActivity()) {
                        // do nothing
                    }
                }

                else -> {
                    if (blockVote) {
                        doBlockVote(request)
                    } else {
                        doVote(request)
                    }
                }
            }
        }
    }

    private suspend fun doBlockVote(request: UsernameRequest) {
        // perform block vote
        val vote = when (viewModel.getVotes(request.normalizedLabel).lastOrNull()?.type) {
            UsernameVote.LOCK -> UsernameVote.ABSTAIN
            else -> UsernameVote.LOCK
        }
        if (viewModel.shouldMaybeAskForMoreKeys()) {
            if (viewModel.keysAmount > 0) {
                safeNavigate(
                    UsernameRequestsFragmentDirections.requestsToAddVotingKeysFragment(
                        request.normalizedLabel,
                        vote
                    )
                )
            } else {
                safeNavigate(
                    UsernameRequestsFragmentDirections.requestsToVotingKeyInputFragment(
                        request.requestId,
                        vote
                    )
                )
            }
        } else {
            viewModel.submitVote(request.requestId, vote)
        }
    }

    private suspend fun doVote(request: UsernameRequest) {
        val lastVote = viewModel.getVotes(request.normalizedLabel).lastOrNull()
        val voteType = when {
            lastVote == null -> UsernameVote.APPROVE
            lastVote.type == UsernameVote.APPROVE && lastVote.identity == request.identity -> UsernameVote.ABSTAIN
            else -> UsernameVote.APPROVE
        }
        if (viewModel.shouldMaybeAskForMoreKeys()) {
            if (viewModel.keysAmount > 0) {
                safeNavigate(
                    UsernameRequestsFragmentDirections.requestsToAddVotingKeysFragment(
                        request.requestId,
                        voteType
                    )
                )
            } else {
                safeNavigate(
                    UsernameRequestsFragmentDirections.requestsToVotingKeyInputFragment(
                        request.requestId,
                        voteType
                    )
                )
            }
        } else {
            viewModel.submitVote(request.requestId, voteType)
        }
    }
    private fun showFirstTimeInfo() {
        if (!isShowingFirstTimeDialog) {
            isShowingFirstTimeDialog = true
            lifecycleScope.launch {
                delay(200)
                AdaptiveDialog.create(
                    R.drawable.ic_user_list,
                    getString(R.string.voting_duplicates_only_title),
                    getString(R.string.voting_duplicates_only_message),
                    getString(R.string.button_ok)
                ).showAsync(requireActivity())
                isShowingFirstTimeDialog = false
                viewModel.setFirstTimeInfoShown()
            }
        }
    }

    private fun setState(requests: List<UsernameRequestGroupView>) {
        binding.filterSubtitle.text = getString(R.string.n_usernames, requests.size)
        binding.filterSubtitle.isVisible = requests.isNotEmpty()
        binding.searchPanel.isVisible = requests.isNotEmpty()
        binding.quickVoteButton.isVisible = requests.isNotEmpty() && viewModel.keysAmount > 0
        binding.noItemsTxt.isVisible = requests.isEmpty()
    }

    private fun setList(adapter: UsernameRequestGroupAdapter, requests: List<UsernameRequestGroupView>) {
        itemList = requests
        val list = filterByQuery(itemList, binding.search.text.toString())
        val layoutManager = binding.requestGroups.layoutManager as LinearLayoutManager
        val scrollPosition = layoutManager.findFirstVisibleItemPosition()
        val listForAdapter = if (list.isNotEmpty() && viewModel.filterState.value.groupByOption != UsernameGroupOption.VotingPeriodNone) {
            list.groupBy {
                Instant.ofEpochMilli(it.votingEndDate).atZone(ZoneId.systemDefault()).toLocalDate()
            }.map {
                val outList = mutableListOf<UsernameRequestRowView>()
                outList.add(UsernameRequestRowView(it.key))
                outList.apply { addAll(it.value) }
            }.reduce { acc, list -> acc.apply { addAll(list) } }
        } else {
            requests
        }
        adapter.submitList(listForAdapter)
        binding.requestGroups.scrollToPosition(scrollPosition)
    }

    /**
     * Returns a list of [UsernameRequestGroupView] where the username of the group or the label or normalizedLabel
     * of any related request contains [query] text.
     */
    private fun filterByQuery(items: List<UsernameRequestGroupView>, query: String?): List<UsernameRequestGroupView> {
        if (query.isNullOrEmpty()) {
            return items
        }

        return items.filter {
            it.username.contains(query, true) || it.requests.any {
                request -> request.normalizedLabel.contains(query)
            }
        }
    }

    private fun populateAppliedFilters(state: FiltersUIState) {
        val sortByOptionNames = requireContext().getStringArrayOrDefault(
            R.array.usernames_sort_by_options,
            UsernameSortOption.entries.size
        )
        val appliedFilterNames = mutableListOf<String>()

        if (state.sortByOption != UsernameSortOption.DateDescending) {
            appliedFilterNames.add(sortByOptionNames[state.sortByOption.ordinal])
        }

        if (state.onlyDuplicates) {
            appliedFilterNames.add(getString(R.string.only_duplicates))
        }

        if (state.onlyLinks) {
            appliedFilterNames.add(getString(R.string.only_links_short))
        }

        binding.filteredByTxt.text = appliedFilterNames.joinToString(", ")
    }

    /**
     * Display the toast regarding the last vote
     */
    private fun showVoteIndicator(
        votes: List<String>,
        usernames: List<String>,
        status: Status,
        isQuickVoting: Boolean
    ) {
        // Either list can be absent: the worker's missing-input early returns carry
        // neither, and `usernames.first()` below would throw on an empty one. Showing
        // nothing beats crashing the observer and losing the outcome entirely.
        if (votes.isEmpty() || usernames.isEmpty()) {
            return
        }
        val voteChoice = UsernameVoteChoice.decode(votes.first())
        val isCancelled = voteChoice == UsernameVoteChoice.Abstain
        val username = if (usernames.size > 1) getString(R.string.quick_vote) else usernames.first()
        if (isQuickVoting) {
            // show dialog about 1 vote left if necessary
            showQuickVotingResults(usernames)
        }
        val toastText = when (status) {
            Status.SUCCESS -> when (voteChoice) {
                UsernameVoteChoice.Abstain -> getString(R.string.cancel_submitted, username)
                UsernameVoteChoice.Lock -> getString(R.string.block_submitted, username)
                is UsernameVoteChoice.TowardsIdentity -> {
                    if (isQuickVoting) {
                        getString(R.string.quick_vote_submitted)
                    } else {
                        getString(R.string.vote_submitted, username)
                    }
                }
            }
            Status.LOADING -> when (voteChoice) {
                UsernameVoteChoice.Abstain -> getString(R.string.cancel_submitting, username)
                UsernameVoteChoice.Lock -> getString(R.string.block_submitting, username)
                is UsernameVoteChoice.TowardsIdentity -> {
                    if (isQuickVoting) {
                        getString(R.string.vote_submitting, username)
                    } else {
                        getString(R.string.vote_submitting, username)
                    }
                }
            }
            Status.ERROR -> when (voteChoice) {
                UsernameVoteChoice.Abstain -> getString(R.string.cancel_submitted_error, username)
                UsernameVoteChoice.Lock -> getString(R.string.block_submitted_error, username)
                is UsernameVoteChoice.TowardsIdentity -> getString(R.string.vote_submitted_error, username)
            }
            Status.CANCELED -> return
        }
        binding.voteSubmittedTxt.text = toastText
        binding.voteSubmittedIcon.isVisible = !isCancelled
        binding.voteSubmittedIndicator.alpha = 0f
        binding.voteSubmittedIndicator.isVisible = true

        val animationDuration = 300L
        binding.voteSubmittedIndicator.animate()
            .alpha(1f)
            .setDuration(animationDuration)
            .setListener(null)
            .start()

        viewModel.voteHandled()
        // replace with our custom toast?
        binding.voteSubmittedIndicator.postDelayed({
            if (isAdded && viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                binding.voteSubmittedIndicator.animate()
                    .alpha(0f)
                    .setDuration(animationDuration)
                    .withEndAction {
                        binding.voteSubmittedIndicator.isVisible = false
                    }
                    .start()
            }
        }, 3000L)
    }

    /**
     * Display a dialog for any usernames that have only one vote remaining after quick voting
     */
    private fun showQuickVotingResults(usernames: List<String>) {
        lifecycleScope.launch {
            val usernamesWithOneVoteLeft = viewModel.getUsernamesByVotesLeft(usernames, 1)
            if (usernamesWithOneVoteLeft.isNotEmpty()) {
                OneVoteLeftDialogFragment.newInstance(usernamesWithOneVoteLeft).show(requireActivity())
            }
        }
    }
}
