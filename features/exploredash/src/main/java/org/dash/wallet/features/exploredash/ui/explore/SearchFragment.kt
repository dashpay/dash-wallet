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

package org.dash.wallet.features.exploredash.ui.explore

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewPropertyAnimator
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.net.toUri
import androidx.core.view.*
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.navigation.fragment.navArgs
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.firebase.FirebaseNetworkException
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.Status
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.ui.components.DashWalletTheme
import org.dash.wallet.common.ui.decorators.ListDividerDecorator
import org.dash.wallet.common.ui.dialogs.AdaptiveDialog
import org.dash.wallet.common.ui.observeOnDestroy
import org.dash.wallet.common.ui.setRoundedBackground
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.common.util.*
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.explore.model.Atm
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.data.explore.model.MerchantType
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.dash.wallet.features.exploredash.data.explore.model.SearchResult
import org.dash.wallet.features.exploredash.databinding.FragmentSearchBinding
import org.dash.wallet.features.exploredash.ui.adapters.MerchantLocationsHeaderAdapter
import org.dash.wallet.features.exploredash.ui.adapters.MerchantsAtmsResultAdapter
import org.dash.wallet.features.exploredash.ui.adapters.MerchantsLocationsAdapter
import org.dash.wallet.features.exploredash.ui.adapters.SearchHeaderAdapter
import org.dash.wallet.features.exploredash.ui.dashspend.DashSpendUserAuthFragment
import org.dash.wallet.features.exploredash.ui.dashspend.DashSpendViewModel
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.DashSpendLoginInfoDialog
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.DashSpendTermsDialog
import org.dash.wallet.features.exploredash.ui.explore.dialogs.ExploreDashInfoDialog
import org.dash.wallet.features.exploredash.ui.extensions.*
import org.dash.wallet.features.exploredash.utils.exploreViewModels
import org.slf4j.LoggerFactory

@AndroidEntryPoint
class SearchFragment : Fragment(R.layout.fragment_search) {
    companion object {
        private const val SCROLL_OFFSET_FOR_UP = 700
        private const val SYNC_ERROR_DISPLAY_MS = 15_000L
        private val log = LoggerFactory.getLogger(SearchFragment::class.java)
    }

    private val binding by viewBinding(FragmentSearchBinding::bind)
    private val viewModel by exploreViewModels<ExploreViewModel>()
    private val dashSpendViewModel by exploreViewModels<DashSpendViewModel>()
    private val args by navArgs<SearchFragmentArgs>()

    private var bottomSheetWasExpanded: Boolean = false
    private var isKeyboardShowing: Boolean = false
    private var hasLocationBeenRequested: Boolean = false
    private var previousScreenState: ScreenState = ScreenState.SearchResults
    private var onBackPressedCallback: OnBackPressedCallback? = null
    private var transitionAnimator: AnimatorSet? = null
    private var manageGpsAnimator: ViewPropertyAnimator? = null
    private var syncErrorJob: Job? = null

    private val isPhysicalSearch: Boolean
        get() = viewModel.exploreTopic == ExploreTopic.ATMs || viewModel.filterMode.value == FilterMode.Nearby

    private val isMerchantTopic
        get() = viewModel.exploreTopic == ExploreTopic.Merchants

    private val permissionRequestLauncher = registerPermissionLauncher { isGranted ->
        if (isGranted) {
            viewModel.monitorUserLocation()
        }
    }

    private val permissionRequestSettings = registerPermissionLauncher { isGranted ->
        if (isGranted) {
            viewModel.monitorUserLocation()
        } else {
            openAppSettings()
        }
    }

    private lateinit var searchHeaderAdapter: SearchHeaderAdapter

    private val searchResultsAdapter = MerchantsAtmsResultAdapter { item, _ ->
        hideKeyboard()

        if (item is Merchant) {
            // the details screen refreshes the merchant when it opens (setupScreenTransitions)
            lifecycleScope.launch { viewModel.openMerchantDetails(item, true) }
        } else if (item is Atm) {
            viewModel.openAtmDetails(item)
        }
    }

    private val merchantLocationsAdapter = MerchantsLocationsAdapter { merchant, _ ->
        lifecycleScope.launch { viewModel.openMerchantDetails(merchant) }
    }

    private val searchResultsDecorator: ListDividerDecorator by lazy {
        val divider = ContextCompat.getDrawable(requireContext(), R.drawable.list_divider)!!
        ListDividerDecorator(
            divider,
            showAfterLast = false,
            marginStart = resources.getDimensionPixelOffset(R.dimen.divider_margin_horizontal)
        )
    }

    private var savedSearchScrollPosition: Int = -1
    private var savedLocationsScrollPosition: Int = -1

    private var lastSyncProgress: Resource<Double> = Resource.success(100.0)

    // State variables for ItemDetails compose content
    private var selectedProvider: GiftCardProviderType by mutableStateOf(GiftCardProviderType.CTX)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val binding = binding // Avoids IllegalStateException in onStateChanged callback
        val bottomSheet = BottomSheetBehavior.from(binding.contentPanel)
        bottomSheet.state = BottomSheetBehavior.STATE_EXPANDED
        bottomSheet.halfExpandedRatio = ResourcesCompat.getFloat(
            resources,
            if (args.type == ExploreTopic.Merchants) {
                R.dimen.merchant_half_expanded_ratio
            } else {
                R.dimen.atm_half_expanded_ratio
            }
        )

        searchHeaderAdapter = SearchHeaderAdapter(args.type)
        setupBackNavigation()
        setupFilters(bottomSheet, args.type)
        setupSearchInput(bottomSheet)
        setupSearchResults()
        setupItemDetails()
        setupScreenTransitions()

        viewModel.init(args.type)

        binding.toolbarTitle.text = getToolbarTitle()
        binding.recenterMapBtn.setOnClickListener { viewModel.recenterMapCallback.call() }

        binding.infoButton.setOnClickListener {
            ExploreDashInfoDialog().show(requireActivity())
        }

        binding.infoButton.setOnClickListener {
            ExploreDashInfoDialog().show(requireActivity())
        }

        binding.manageGpsView.managePermissionsBtn.setOnClickListener {
            // View-scoped: the flow suspends on a config read before touching the permission
            // launcher and requireActivity().
            viewLifecycleOwner.lifecycleScope.launch {
                runLocationFlow(viewModel.exploreTopic, viewModel.exploreConfig, permissionRequestSettings)
            }
        }

        dashSpendViewModel.observeDashSpendState(selectedProvider)

        viewModel.isLocationEnabled.observe(viewLifecycleOwner) {
            val item = viewModel.selectedItem.value
            val isOnline = item?.type == MerchantType.ONLINE
            bottomSheet.isDraggable = isBottomSheetDraggable()
            bottomSheet.state = setBottomSheetState(isOnline)
            refreshManageGpsView()
        }

        viewModel.allMerchantLocations.observe(viewLifecycleOwner) { merchantLocations ->
            merchantLocationsAdapter.submitList(merchantLocations)
        }

        viewModel.syncStatus.observe(viewLifecycleOwner) { syncProgress ->
            lastSyncProgress = syncProgress
            when (syncProgress.status) {
                Status.LOADING -> {
                    binding.apply {
                        syncStatus.isVisible = true
                        progress.isVisible = true
                        progress.progress = syncProgress.data?.toInt() ?: 0
                        syncStatus.setBackgroundResource(R.color.dash_blue)
                        syncStatus.alpha = 0.90f
                        syncMessage.text = getString(R.string.sync_in_progress_not_complete)
                        searchHeaderAdapter.allowSpaceForMessage = true
                        recenterMapBtnSpacer.isVisible = true
                    }
                }
                Status.SUCCESS -> {
                    clearSyncStatus(binding)
                }
                Status.ERROR -> {
                    showError(binding)
                }
                Status.CANCELED -> {
                    // this is not currently used
                    binding.apply {
                        syncStatus.isVisible = true
                        searchHeaderAdapter.allowSpaceForMessage = true
                        recenterMapBtnSpacer.isVisible = true
                        syncMessage.text = getString(R.string.sync_in_progress_canceled)
                    }
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (args.type == ExploreTopic.Merchants && !dashSpendViewModel.checkToken()) {
                    AdaptiveDialog.create(
                        null,
                        getString(R.string.token_expired_title),
                        getString(R.string.token_expired_message),
                        getString(R.string.button_okay)
                    ).show(requireActivity()) {
                        if (isAdded) {
                            showLoginDialog(GiftCardProviderType.CTX) // TODO: piggycards token expiration
                        }
                    }
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            log.info("purchase from IP:  {}", getPublicIPAddress())
            log.info("country from IP: {}", getCountryCodeFromIP())
        }
    }

    private fun showError(binding: FragmentSearchBinding) {
        binding.apply {
            syncStatus.isVisible = true
            syncStatus.setBackgroundResource(R.color.dash_red)
            syncStatus.alpha = 1.0f
            progress.isVisible = false
            searchHeaderAdapter.allowSpaceForMessage = true
            recenterMapBtnSpacer.isVisible = true
            when (lastSyncProgress.exception) {
                is FirebaseNetworkException -> {
                    // if the network is unreachable, show the error for 15 seconds
                    syncMessage.text = getString(R.string.sync_in_progress_network_error)
                    // View-scoped rather than a bare Handler: a raw postDelayed held the whole
                    // destroyed view tree for 15s after onDestroyView(). Cancelling the previous
                    // job also stops an older timer from clearing a freshly shown error early.
                    syncErrorJob?.cancel()
                    syncErrorJob = viewLifecycleOwner.lifecycleScope.launch {
                        delay(SYNC_ERROR_DISPLAY_MS)
                        clearSyncStatus(binding)
                        viewModel.setObservedLastError()
                    }
                }
                else -> syncMessage.text = getString(R.string.sync_in_progress_error)
            }
        }
    }

    // passing binding avoids IllegalStateException in onStateChanged callback
    private fun clearSyncStatus(binding: FragmentSearchBinding) {
        binding.apply {
            syncStatus.isVisible = false
            searchHeaderAdapter.allowSpaceForMessage = false
            recenterMapBtnSpacer.isVisible = false
        }
    }

    override fun onResume() {
        super.onResume()

        if (isLocationPermissionGranted) {
            viewModel.monitorUserLocation()
        }
    }

    override fun onDestroyView() {
        // Cancel any in-flight transition so its doOnEnd callback doesn't run
        // against a destroyed view binding.
        transitionAnimator?.cancel()
        transitionAnimator = null
        manageGpsAnimator?.cancel()
        manageGpsAnimator = null
        syncErrorJob = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            viewModel.onExitSearch()
        } catch (e: IllegalArgumentException) {
            // Handle case where nav graph is no longer on back stack after process death
        }
        onBackPressedCallback?.remove()
    }

    private fun startTransitionAnimator(animator: AnimatorSet) {
        transitionAnimator?.cancel()
        transitionAnimator = animator
        animator.start()
    }

    // True only when the view binding can be safely accessed. Note that during onDestroyView()
    // the view's LifecycleOwner is already DESTROYED while getView() is still non-null, so checking
    // the view alone isn't enough to guard a transition's doOnEnd callback against cancellation.
    private val isViewBindingReady: Boolean
        get() = view != null &&
            viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.INITIALIZED)

    private fun refreshManageGpsView() {
        val isLocationEnabled = viewModel.isLocationEnabled.value ?: false
        val isNearby = viewModel.filterMode.value == FilterMode.Nearby
        val isTabDisabled = !isLocationEnabled && isNearby
        searchHeaderAdapter.controlsVisible = !isTabDisabled

        // Hold the view directly: the end action can run after onDestroyView(), when reading
        // the binding delegate would throw.
        val manageGpsRoot = binding.manageGpsView.root

        if (isTabDisabled) {
            manageGpsRoot.isVisible = true
        }

        manageGpsAnimator?.cancel()
        manageGpsAnimator = manageGpsRoot
            .animate()
            .alpha(if (isTabDisabled) 1f else 0f)
            .setDuration(300)
            .withEndAction { manageGpsRoot.isVisible = isTabDisabled }
        manageGpsAnimator?.start()
    }

    private fun setupFilters(bottomSheet: BottomSheetBehavior<ConstraintLayout>, topic: ExploreTopic) {
        // Try to restore the last selected filter mode, otherwise use defaults
        val savedFilterMode = viewModel.getLastSelectedFilterMode()
        val defaultMode = savedFilterMode ?: when {
            topic == ExploreTopic.ATMs -> FilterMode.All
            isLocationPermissionGranted -> FilterMode.Nearby
            else -> FilterMode.Online
        }

        viewModel.setFilterMode(defaultMode)

        searchHeaderAdapter.setOnFilterOptionChosen { mode ->
            viewModel.setFilterMode(mode)
        }

        searchHeaderAdapter.setOnFilterButtonClicked {
            viewModel.logFiltersOpened(true)
            openFilters()
        }

        binding.filterPanel.setOnClickListener {
            viewModel.logFiltersOpened(false)
            openFilters()
        }

        viewModel.filterMode.observe(viewLifecycleOwner) { mode ->
            binding.noResultsPanel.isVisible = false
            searchHeaderAdapter.title = getSearchTitle()
            searchHeaderAdapter.subtitle = getSearchSubtitle()
            searchHeaderAdapter.setFilterMode(mode)
            binding.filterPanel.isVisible = shouldShowFiltersPanel()
            refreshManageGpsView()

            if (mode == FilterMode.Online) {
                bottomSheet.isDraggable = false

                if (viewModel.selectedItem.value == null) {
                    bottomSheet.state = BottomSheetBehavior.STATE_EXPANDED
                    bottomSheetWasExpanded = true
                }
            } else {
                if (isLocationPermissionGranted) {
                    bottomSheet.state = setBottomSheetState()
                    bottomSheet.isDraggable = isBottomSheetDraggable()
                    bottomSheetWasExpanded = false
                } else if (!hasLocationBeenRequested) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        requestLocationPermission(
                            viewModel.exploreTopic,
                            viewModel.exploreConfig,
                            permissionRequestLauncher
                        )
                        // Shouldn't show location request on filter option switch more than once per session
                        hasLocationBeenRequested = true
                    }
                }
            }
        }
    }

    private fun showLoginDialog(provider: GiftCardProviderType) {
        DashSpendLoginInfoDialog.newInstance(provider.logo).show(
            requireActivity(),
            onResult = {
                if (it == true) {
                    DashSpendTermsDialog.newInstance(provider.termsAndConditions).show(requireActivity()) {
                        viewModel.logEvent(AnalyticsConstants.DashSpend.CREATE_ACCOUNT)
                        safeNavigate(
                            SearchFragmentDirections.searchToCtxSpendUserAuthFragment(
                                DashSpendUserAuthFragment.AuthType.CREATE_ACCOUNT,
                                provider
                            )
                        )
                    }
                } else {
                    viewModel.logEvent(AnalyticsConstants.DashSpend.LOGIN)
                    safeNavigate(
                        SearchFragmentDirections.searchToCtxSpendUserAuthFragment(
                            DashSpendUserAuthFragment.AuthType.SIGN_IN,
                            provider
                        )
                    )
                }
            },
            onExtraMessageAction = {
                requireActivity().openCustomTab(
                    provider.termsAndConditions
                )
            }
        )
    }

    private fun openPurchaseGiftCardFragment() {
        when (selectedProvider) {
            GiftCardProviderType.CTX -> safeNavigate(SearchFragmentDirections.searchToPurchaseGiftCardFragment())
            GiftCardProviderType.PiggyCards, GiftCardProviderType.CardsRelay -> safeNavigate(
                SearchFragmentDirections.searchToPurchaseGiftCardFragmentV2()
            )
        }
        viewModel.logEvent(AnalyticsConstants.Explore.MERCHANT_DETAILS_BUY_GIFT_CARD)
    }

    private fun setupSearchInput(bottomSheet: BottomSheetBehavior<ConstraintLayout>) {
        searchHeaderAdapter.setOnSearchQueryChanged {
            binding.noResultsPanel.isVisible = false
            viewModel.submitSearchQuery(it)
        }

        searchHeaderAdapter.setOnSearchQuerySubmitted { hideKeyboard() }

        // Set up keyboard detection using view height changes
        setupKeyboardDetection(bottomSheet)
    }

    private fun setupKeyboardDetection(bottomSheet: BottomSheetBehavior<ConstraintLayout>) {
        val rootView = requireActivity().findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeVisible != isKeyboardShowing) {
                isKeyboardShowing = imeVisible
                if (imeVisible) {
                    bottomSheet.state = BottomSheetBehavior.STATE_EXPANDED
                }
            }
            insets
        }
    }

    private fun setupSearchResults() {
        binding.searchResults.setOnScrollChangeListener { _, _, _, _, _ ->
            binding.upButton.isVisible = shouldShowUpButton()
        }

        binding.upButton.setOnClickListener {
            binding.searchResults.scrollToPosition(0)
        }

        binding.resetFiltersBtn.setOnClickListener {
            viewModel.clearFilters()
            searchHeaderAdapter.clearSearchQuery()
            binding.resetFiltersBtn.isEnabled = false
        }

        viewModel.pagingSearchResults.observe(viewLifecycleOwner) { results ->
            searchResultsAdapter.submitData(viewLifecycleOwner.lifecycle, results)
        }

        viewModel.pagingSearchResultsCount.observe(viewLifecycleOwner) {
            searchHeaderAdapter.subtitle = getSearchSubtitle()
            binding.noResultsPanel.isVisible = it <= 0
        }

        viewModel.searchLocationName.observe(viewLifecycleOwner) { searchHeaderAdapter.title = getSearchTitle() }

        viewModel.appliedFilters.observe(viewLifecycleOwner) { filters ->
            resolveAppliedFilters(filters)
            searchHeaderAdapter.subtitle = getSearchSubtitle()
            binding.resetFiltersBtn.isEnabled =
                filters.query.isNotEmpty() ||
                filters.radius != ExploreViewModel.DEFAULT_RADIUS_OPTION ||
                filters.payment.isNotEmpty() ||
                filters.territory.isNotEmpty()
        }

        viewModel.appliedFilters
            .distinctUntilChangedBy { it.territory }
            .observe(viewLifecycleOwner) {
                val bottomSheet = BottomSheetBehavior.from(binding.contentPanel)
                bottomSheet.isDraggable = isBottomSheetDraggable()
                bottomSheet.state = setBottomSheetState()
            }

        viewLifecycleOwner.observeOnDestroy {
            binding.searchResults.adapter = null
        }
    }

    private fun setupItemDetails() {
        // Set up the ComposeView with proper lifecycle strategy
        binding.itemDetails.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        binding.itemDetails.setContent {
            val item by viewModel.selectedItem.collectAsStateWithLifecycle()
            item?.let {
                DashWalletTheme {
                    ItemDetailsComposable(it)
                }
            }
        }

        // Observe selected item changes
        viewModel.selectedItem.observe(viewLifecycleOwner) { item ->
            if (item != null) {
                binding.toolbarTitle.text = item.name

                if (item is Merchant && item.giftCardProviders.isNotEmpty()) {
                    // A refresh of the open merchant keeps the user's choice while it can still be bought
                    // from; the default is applied when the details open (setupScreenTransitions).
                    selectProvider(
                        GiftCardProviderOptions.keepOrDefault(selectedProvider.name, item.giftCardProviders)
                    )
                }
            } else {
                binding.toolbarTitle.text = getToolbarTitle()
            }
        }
    }

    private fun selectProvider(provider: GiftCardProvider?) {
        provider ?: return
        selectedProvider = GiftCardProviderType.fromProviderName(provider.provider)
        dashSpendViewModel.observeDashSpendState(selectedProvider)
    }

    private fun setupScreenTransitions() {
        viewModel.screenState.observe(viewLifecycleOwner) { state ->
            // View-scoped: this delays before driving the transitions, all of which read the
            // binding, so it must not survive onDestroyView().
            viewLifecycleOwner.lifecycleScope.launch {
                if (isKeyboardShowing) {
                    delay(100)
                }

                when (state) {
                    ScreenState.SearchResults -> {
                        transitToSearchResults()

                        if (savedSearchScrollPosition > 0) {
                            binding.searchResults.scrollToPosition(savedSearchScrollPosition)
                            savedSearchScrollPosition = -1
                        }
                    }
                    ScreenState.Details,
                    ScreenState.DetailsGrouped -> {
                        val layoutManager = binding.searchResults.layoutManager as LinearLayoutManager
                        val firstVisiblePosition = layoutManager.findFirstVisibleItemPosition()

                        if (previousScreenState == ScreenState.SearchResults) {
                            savedSearchScrollPosition = firstVisiblePosition
                        } else if (
                            state == ScreenState.Details && previousScreenState == ScreenState.MerchantLocations
                        ) {
                            savedLocationsScrollPosition = firstVisiblePosition
                        }

                        // the one refresh per opening of the details screen: providers' savings,
                        // enabled state and denominations
                        (viewModel.selectedItem.value as? Merchant)?.let { merchant ->
                            // the first provider row that can be bought from, so a disabled entry is
                            // never preselected
                            selectProvider(GiftCardProviderOptions.defaultSelection(merchant.giftCardProviders))
                            launch { updateIsEnabled(merchant) }
                        }
                        transitToDetails()
                    }
                    ScreenState.MerchantLocations -> {
                        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
                            transitToAllMerchantLocations(savedLocationsScrollPosition > 0)

                            if (savedLocationsScrollPosition > 0) {
                                binding.searchResults.scrollToPosition(savedLocationsScrollPosition)
                                savedLocationsScrollPosition = -1
                            }
                        }
                    }
                    else -> {}
                }

                previousScreenState = state
            }
        }
    }

    private fun setupBackNavigation() {
        binding.backToNearestBtn.setOnClickListener { viewModel.backFromAllMerchantLocations() }

        val hardBackAction = {
            if (viewModel.selectedItem.value != null) {
                viewModel.openSearchResults()
            } else {
                findNavController().popBackStack()
            }
        }

        binding.toolbar.setNavigationOnClickListener {
            hardBackAction.invoke()
        }

        onBackPressedCallback = requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {
            if (isKeyboardVisible()) {
                // If keyboard is visible, hide it first and clear focus
                requireActivity().currentFocus?.clearFocus()
                hideKeyboard()

                // Add small delay to ensure keyboard is hidden and layout adjusts
                viewLifecycleOwner.lifecycleScope.launch {
                    delay(150)
                    // Force window to adjust after keyboard is hidden
                    requireActivity().window?.setSoftInputMode(
                        android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    )
                }
            } else {
                // Normal back behavior
                hardBackAction.invoke()
            }
        }
    }

    private fun transitToDetails() {
        val item = viewModel.selectedItem.value ?: return
        val isOnline = item.type == MerchantType.ONLINE

        val bottomSheet = BottomSheetBehavior.from(binding.contentPanel)
        bottomSheetWasExpanded = bottomSheet.state == BottomSheetBehavior.STATE_EXPANDED
        bottomSheet.isDraggable = isBottomSheetDraggable()
        bottomSheet.state = setBottomSheetState(isOnline)
        binding.contentPanel.setRoundedBackground(R.style.ExploreBottomContentBackground)

        binding.itemDetails.isVisible = true
        binding.upButton.isVisible = false
        binding.filterPanel.isVisible = false

        val animResults = ObjectAnimator.ofFloat(binding.searchResults, View.ALPHA, 0f)
        val animBackButton = ObjectAnimator.ofFloat(binding.backToNearestBtn, View.ALPHA, 0f)
        val animDetails = ObjectAnimator.ofFloat(binding.itemDetails, View.ALPHA, 1f)

        // Keep drag indicator visible if bottom sheet is draggable
        if (bottomSheet.isDraggable) {
            startTransitionAnimator(
                AnimatorSet().apply {
                    playTogether(animResults, animBackButton, animDetails)
                    duration = 200
                    doOnEnd {
                        if (!isViewBindingReady) return@doOnEnd
                        binding.searchResults.isVisible = false
                        binding.backToNearestBtn.isVisible = false
                    }
                }
            )
        } else {
            val animDrag = ObjectAnimator.ofFloat(binding.dragIndicator, View.ALPHA, 0f)
            startTransitionAnimator(
                AnimatorSet().apply {
                    playTogether(animResults, animBackButton, animDrag, animDetails)
                    duration = 200
                    doOnEnd {
                        if (!isViewBindingReady) return@doOnEnd
                        binding.searchResults.isVisible = false
                        binding.dragIndicator.isVisible = false
                        binding.backToNearestBtn.isVisible = false
                    }
                }
            )
        }
    }

    private fun transitToSearchResults() {
        binding.upButton.isVisible = shouldShowUpButton()
        binding.backToNearestBtn.isVisible = false
        val bottomSheet = BottomSheetBehavior.from(binding.contentPanel)
        bottomSheet.isDraggable = isBottomSheetDraggable()
        bottomSheet.expandedOffset = resources.getDimensionPixelOffset(R.dimen.default_expanded_offset)
        bottomSheet.state = setBottomSheetState(bottomSheetWasExpanded)
        binding.contentPanel.setRoundedBackground(R.style.ExploreSearchResultsBackground)

        if (binding.searchResults.itemDecorationCount < 1) {
            binding.searchResults.addItemDecoration(searchResultsDecorator)
        }

        binding.searchResults.adapter = ConcatAdapter(searchHeaderAdapter, searchResultsAdapter)
        searchHeaderAdapter.searchText = viewModel.appliedFilters.value.query

        val layoutParams = binding.searchResults.layoutParams as ConstraintLayout.LayoutParams
        layoutParams.topMargin = resources.getDimensionPixelOffset(R.dimen.search_results_margin_top)
        binding.searchResults.isVisible = true
        binding.dragIndicator.isVisible = true

        val animResults = ObjectAnimator.ofFloat(binding.searchResults, View.ALPHA, 1f)
        val animDrag = ObjectAnimator.ofFloat(binding.dragIndicator, View.ALPHA, 1f)
        val animDetails = ObjectAnimator.ofFloat(binding.itemDetails, View.ALPHA, 0f)
        startTransitionAnimator(
            AnimatorSet().apply {
                playTogether(animResults, animDrag, animDetails)
                duration = 200
                doOnEnd {
                    if (!isViewBindingReady) return@doOnEnd
                    binding.itemDetails.isVisible = false
                    binding.filterPanel.isVisible = shouldShowFiltersPanel()
                }
            }
        )
    }

    private fun transitToAllMerchantLocations(expand: Boolean) {
        binding.upButton.isVisible = shouldShowUpButton()
        binding.filterPanel.isVisible = false

        val canShowNearest = viewModel.canShowNearestLocation()
        binding.backToNearestBtn.isVisible = canShowNearest

        val bottomSheet = BottomSheetBehavior.from(binding.contentPanel)
        bottomSheet.isDraggable = isBottomSheetDraggable()
        bottomSheet.expandedOffset = resources.getDimensionPixelOffset(R.dimen.all_locations_expanded_offset)
        bottomSheet.state = setBottomSheetState(expand)
        binding.contentPanel.setRoundedBackground(R.style.ExploreSearchResultsBackground)

        viewModel.selectedItem.value?.let { item ->
            val header =
                MerchantLocationsHeaderAdapter(
                    item.name ?: "",
                    getMerchantType(item.type),
                    item.logoLocation ?: ""
                )

            if (binding.searchResults.itemDecorationCount > 0) {
                binding.searchResults.removeItemDecorationAt(0)
            }

            binding.searchResults.adapter = ConcatAdapter(header, merchantLocationsAdapter)
            val layoutParams = binding.searchResults.layoutParams as ConstraintLayout.LayoutParams
            layoutParams.topMargin = resources.getDimensionPixelOffset(R.dimen.all_locations_margin_top)
            binding.searchResults.isVisible = true
        }
        binding.dragIndicator.isVisible = false

        val animResults = ObjectAnimator.ofFloat(binding.searchResults, View.ALPHA, 1f)
        val animBackButton = ObjectAnimator.ofFloat(binding.backToNearestBtn, View.ALPHA, 1f)
        val animDetails = ObjectAnimator.ofFloat(binding.itemDetails, View.ALPHA, 0f)
        startTransitionAnimator(
            AnimatorSet().apply {
                playTogether(animResults, animBackButton, animDetails)
                duration = 200
                doOnEnd {
                    if (!isViewBindingReady) return@doOnEnd
                    binding.itemDetails.isVisible = false
                }
            }
        )
    }

    private fun getToolbarTitle(): String {
        return when (viewModel.exploreTopic) {
            ExploreTopic.Merchants -> getString(R.string.explore_where_to_spend)
            else -> getString(R.string.explore_atms)
        }
    }

    private fun getSearchTitle(): String {
        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            if (viewModel.filterMode.value == FilterMode.Online) {
                return getString(R.string.explore_online_merchant)
            }

            if (viewModel.filterMode.value == FilterMode.All) {
                return getString(R.string.explore_all_merchants)
            }
        }

        val locationName = viewModel.searchLocationName.value

        return if (locationName.isNullOrEmpty()) {
            getString(R.string.explore_search_results)
        } else {
            locationName
        }
    }

    private fun getSearchSubtitle(): String {
        if (viewModel.isLocationEnabled.value != true || !isPhysicalSearch) {
            return ""
        }

        val searchLocation = viewModel.appliedFilters.value.territory.ifEmpty {
            val radiusOption = viewModel.appliedFilters.value.radius
            resources.getQuantityString(
                if (viewModel.isMetric) R.plurals.radius_kilometers else R.plurals.radius_miles,
                radiusOption,
                radiusOption
            )
        }

        val resultSize = viewModel.pagingSearchResultsCount.value ?: 0
        val quantityStr =
            if (viewModel.exploreTopic == ExploreTopic.Merchants) {
                if (resultSize == 0) {
                    getString(R.string.explore_no_merchants)
                } else {
                    resources.getQuantityString(R.plurals.explore_merchant_amount, resultSize, resultSize)
                }
            } else {
                if (resultSize == 0) {
                    getString(R.string.explore_no_atms)
                } else {
                    resources.getQuantityString(R.plurals.explore_atm_amount, resultSize, resultSize)
                }
            }

        return getString(R.string.explore_in_radius, quantityStr, searchLocation)
    }

    private fun resolveAppliedFilters(filters: FilterOptions) {
        val appliedFilterNames = mutableListOf<String>()

        if (filters.payment.isNotEmpty()) {
            appliedFilterNames.add(
                getString(
                    if (filters.payment == PaymentMethod.DASH) {
                        R.string.explore_pay_with_dash
                    } else {
                        R.string.explore_pay_gift_card
                    }
                )
            )
        }

        if (filters.territory.isNotEmpty()) {
            appliedFilterNames.add(filters.territory)
        }

        if (isPhysicalSearch) {
            appliedFilterNames.add(
                resources.getQuantityString(
                    if (viewModel.isMetric) R.plurals.radius_kilometers else R.plurals.radius_miles,
                    filters.radius,
                    filters.radius
                )
            )
        }

        binding.filterPanel.isVisible = shouldShowFiltersPanel()
        binding.filteredByTxt.text = appliedFilterNames.joinToString(", ")

        val bottomSheet = BottomSheetBehavior.from(binding.contentPanel)
        val bottomSheetPeekHeight = resources.getDimensionPixelOffset(R.dimen.search_content_peek_height)

        if (appliedFilterNames.any()) {
            bottomSheet.peekHeight = binding.filterPanel.measuredHeight + bottomSheetPeekHeight
        } else {
            bottomSheet.peekHeight = bottomSheetPeekHeight
        }
    }

    private fun shouldShowFiltersPanel(): Boolean {
        return viewModel.selectedItem.value == null &&
            viewModel.isLocationEnabled.value == true &&
            (
                isPhysicalSearch || viewModel.appliedFilters.value.payment.isNotEmpty() ||
                    viewModel.appliedFilters.value.territory.isNotEmpty()
                )
    }

    private fun openFilters() {
        safeNavigate(SearchFragmentDirections.searchToFilters())
    }

    private fun hideKeyboard() {
        val inputManager = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager?
        inputManager?.hideSoftInputFromWindow(requireActivity().window.decorView.windowToken, 0)
    }

    private fun isKeyboardVisible(): Boolean {
        return isKeyboardShowing
    }

    private fun shouldShowUpButton(): Boolean {
        val offset = binding.searchResults.computeVerticalScrollOffset()
        return offset > SCROLL_OFFSET_FOR_UP
    }

    private fun isBottomSheetDraggable(): Boolean {
        val screenState = viewModel.screenState.value
        val isDetails = screenState == ScreenState.DetailsGrouped || screenState == ScreenState.Details
        val nearbySearch = viewModel.appliedFilters.value.territory.isEmpty() &&
            viewModel.isLocationEnabled.value == true
        val locationEnabled = viewModel.isLocationEnabled.value == true
        val isOnlineMerchant = viewModel.selectedItem.value?.type == MerchantType.ONLINE

        return (isDetails && !isOnlineMerchant) || (!isDetails && nearbySearch && locationEnabled)
    }

    @BottomSheetBehavior.State
    private fun setBottomSheetState(forceExpand: Boolean = false): Int {
        val screenState = viewModel.screenState.value
        val isDetails = screenState == ScreenState.DetailsGrouped || screenState == ScreenState.Details
        val nearbySearch = viewModel.appliedFilters.value.territory.isEmpty() &&
            viewModel.isLocationEnabled.value == true

        return when {
            forceExpand -> BottomSheetBehavior.STATE_EXPANDED
            isDetails -> BottomSheetBehavior.STATE_HALF_EXPANDED
            nearbySearch -> BottomSheetBehavior.STATE_HALF_EXPANDED
            else -> BottomSheetBehavior.STATE_EXPANDED
        }
    }

    private suspend fun updateIsEnabled(merchant: Merchant) {
        val updatedMerchant = dashSpendViewModel.updateMerchantDetailsForAllProviders(merchant)
        // a refresh that ends after the user opened another merchant must not bring this one back
        if (viewModel.selectedItem.value === merchant) {
            viewModel.updateSelectedItem(updatedMerchant)
        }
    }

    private fun openMaps(item: SearchResult) {
        val uri = if (!item.googleMaps.isNullOrBlank()) {
            item.googleMaps
        } else {
            getString(R.string.explore_maps_intent_uri, item.latitude!!, item.longitude!!)
        }

        uri?.let {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri())
            startActivity(intent)
        }
    }

    private fun dialPhone(phone: String) {
        val intent = Intent(Intent.ACTION_DIAL, "tel: $phone".toUri())
        startActivity(intent)
    }

    private fun openWebsite(website: String) {
        val fixedUrl = if (!website.startsWith("http")) "https://$website" else website
        val intent = Intent(Intent.ACTION_VIEW, fixedUrl.toUri())
        startActivity(intent)
    }

    private fun getMerchantType(type: String?): String {
        return when (cleanMerchantTypeValue(type)) {
            MerchantType.ONLINE -> getString(R.string.explore_online_merchant)
            MerchantType.PHYSICAL -> getString(R.string.explore_physical_merchant)
            MerchantType.BOTH -> getString(R.string.explore_both_types_merchant)
            else -> ""
        }
    }

    private fun cleanMerchantTypeValue(value: String?): String? {
        return value?.trim()?.lowercase()?.replace(" ", "_")
    }

    @Composable
    private fun ItemDetailsComposable(item: SearchResult) {
        val state by dashSpendViewModel.dashSpendState.collectAsStateWithLifecycle()
        val currentItem by viewModel.selectedItem.collectAsStateWithLifecycle()

        currentItem?.let {
            ItemDetails(
                item = it,
                isLoggedIn = state.isLoggedIn,
                userEmail = state.email,
                selectedProvider = selectedProvider,
                onProviderSelected = { provider ->
                    selectedProvider = GiftCardProviderType.fromProviderName(provider.provider)
                    dashSpendViewModel.observeDashSpendState(selectedProvider)
                },
                onSendDashClicked = { isPayingWithDash ->
                    if (isPayingWithDash) {
                        viewModel.logEvent(AnalyticsConstants.Explore.MERCHANT_DETAILS_PAY_WITH_DASH)
                    }
                    deepLinkNavigate(DeepLinkDestination.SendDash(source = "explore"))
                },
                onReceiveDashClicked = {
                    deepLinkNavigate(DeepLinkDestination.ReceiveDash(source = "explore"))
                },
                onShowAllLocationsClicked = {
                    viewModel.selectedItem.value?.let { merchant ->
                        if (merchant is Merchant && merchant.merchantId != null && !merchant.source.isNullOrEmpty()) {
                            viewModel.openAllMerchantLocations(merchant.merchantId!!, merchant.source!!)
                        }
                    }
                },
                onBackButtonClicked = {
                    viewModel.backFromMerchantLocation()
                },
                onNavigationButtonClicked = {
                    openMaps(item)
                },
                onDialPhoneButtonClicked = {
                    if (isMerchantTopic) {
                        viewModel.logEvent(AnalyticsConstants.Explore.MERCHANT_DETAILS_DIAL_PHONE_CALL)
                    }
                    it.phone?.let { phone -> dialPhone(phone) }
                },
                onOpenWebsiteButtonClicked = {
                    if (isMerchantTopic) {
                        viewModel.logEvent(AnalyticsConstants.Explore.MERCHANT_DETAILS_OPEN_WEBSITE)
                    }
                    it.website?.let { website -> openWebsite(website) }
                },
                onBuyGiftCardButtonClicked = {
                    // View-scoped: isUserSignedInService() can hit the network to refresh an
                    // expired token, and showLoginDialog() then needs requireActivity().
                    viewLifecycleOwner.lifecycleScope.launch {
                        dashSpendViewModel.selectedProvider = selectedProvider
                        if (!dashSpendViewModel.isUserSignedInService(selectedProvider)) {
                            showLoginDialog(selectedProvider)
                        } else {
                            openPurchaseGiftCardFragment() // TODO: service
                        }
                    }
                },
                onExploreLogOutClicked = {
                    lifecycleScope.launch {
                        dashSpendViewModel.logout(selectedProvider)
                    }
                }
            )
        }
    }
}
