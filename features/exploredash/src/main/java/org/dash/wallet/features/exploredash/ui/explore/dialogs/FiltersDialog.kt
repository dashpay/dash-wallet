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

package org.dash.wallet.features.exploredash.ui.explore.dialogs

import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.TextAppearanceSpan
import android.view.View
import android.widget.CheckBox
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.dash.wallet.common.ui.dialogs.OffsetDialogFragment
import org.dash.wallet.common.ui.radio_group.IconifiedViewItem
import org.dash.wallet.common.ui.radio_group.OptionPickerDialog
import org.dash.wallet.common.ui.radio_group.RadioGroupAdapter
import org.dash.wallet.common.ui.radio_group.setupRadioGroup
import org.dash.wallet.common.ui.viewBinding
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.dash.wallet.features.exploredash.data.explore.model.SortOption
import org.dash.wallet.features.exploredash.databinding.DialogFiltersBinding
import org.dash.wallet.features.exploredash.ui.explore.DenomOption
import org.dash.wallet.features.exploredash.ui.explore.ExploreTopic
import org.dash.wallet.features.exploredash.ui.explore.ExploreViewModel
import org.dash.wallet.features.exploredash.ui.explore.FilterMode
import org.dash.wallet.features.exploredash.ui.explore.ProviderFilter
import org.dash.wallet.features.exploredash.ui.extensions.isLocationPermissionGranted
import org.dash.wallet.features.exploredash.ui.extensions.openAppSettings
import org.dash.wallet.features.exploredash.ui.extensions.registerPermissionLauncher
import org.dash.wallet.features.exploredash.ui.extensions.runLocationFlow
import org.dash.wallet.features.exploredash.utils.exploreViewModels

@AndroidEntryPoint
class FiltersDialog : OffsetDialogFragment(R.layout.dialog_filters) {
    override val backgroundStyle = R.style.PrimaryBackground

    private val radiusOptions = listOf(1, 5, 20, 50)
    private var selectedRadiusOption: Int = ExploreViewModel.DEFAULT_RADIUS_OPTION
    private var sortOption = ExploreViewModel.DEFAULT_SORT_OPTION
    private var selectedTerritory: String = ""
    private var dashPaymentOn: Boolean = true

    private var sortOptions = listOf<SortOption>()

    private val binding by viewBinding(DialogFiltersBinding::bind)
    private val viewModel by exploreViewModels<ExploreViewModel>()

    private var territoriesJob: Deferred<List<String>>? = null
    private var radiusOptionsAdapter: RadioGroupAdapter? = null
    private var sortByOptionsAdapter: RadioGroupAdapter? = null

    private val permissionRequestLauncher = registerPermissionLauncher { isGranted ->
        if (isGranted) {
            viewModel.monitorUserLocation()
        } else {
            openAppSettings()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            setupPaymentMethods()
        } else {
            binding.paymentMethods.isVisible = false
            binding.paymentMethodsLabel.isVisible = false
            binding.giftCardTypesLabel.isVisible = false
            binding.giftCardTypes.isVisible = false
        }

        viewModel.isLocationEnabled.observe(viewLifecycleOwner) {
            if (viewModel.filterMode.value != FilterMode.Online && viewModel.filterMode.value != FilterMode.All) {
                setupRadiusOptions()
                setupTerritoryFilter()
                setupLocationPermission()
            } else {
                binding.locationLabel.isVisible = false
                binding.locationBtn.isVisible = false
                binding.radiusLabel.isVisible = false
                binding.radiusCard.isVisible = false
                binding.locationSettingsLabel.isVisible = false
                binding.locationSettingsBtn.isVisible = false
            }
        }

        setupSortByOptions()

        binding.applyButton.setOnClickListener {
            applyFilters()
            dismiss()
        }

        checkResetButton()

        binding.resetFiltersBtn.setOnClickListener { resetFilters() }
        binding.collapseButton.setOnClickListener {
            viewModel.isDialogDismissedOnCancel = true
            dismiss()
        }
    }

    private fun setupPaymentMethods() {
        // Initialize spending options based on current filter state (see ProviderFilter)
        val currentPayment = viewModel.appliedFilters.value.payment
        val currentProviders = viewModel.appliedFilters.value.provider
        val giftCardsOn = currentPayment != PaymentMethod.DASH

        dashPaymentOn = currentPayment != PaymentMethod.GIFT_CARD
        binding.dashOption.isChecked = dashPaymentOn
        giftCardOptions().forEach { (provider, option) ->
            option.text = giftCardOptionLabel(providerTitle(provider))
            option.isChecked = giftCardsOn && ProviderFilter.isSelected(currentProviders, provider)
        }

        binding.dashOption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && !anyGiftCardOn()) {
                // At least one option must be selected
                giftCardOptions().forEach { (_, option) -> option.isChecked = true }
            }

            dashPaymentOn = isChecked
            updateGiftCardVisibility()
            checkResetButton()
        }

        giftCardOptions().forEach { (_, option) ->
            option.setOnCheckedChangeListener { _, isChecked ->
                if (!isChecked && !binding.dashOption.isChecked && !anyGiftCardOn()) {
                    // At least one option must be selected
                    binding.dashOption.isChecked = true
                }

                updateGiftCardVisibility()
                checkResetButton()
            }
        }

        binding.fixedDenomOption.isChecked = viewModel.appliedFilters.value.denominationType != DenomOption.Flexible
        binding.flexibleAmountOption.isChecked = viewModel.appliedFilters.value.denominationType != DenomOption.Fixed

        binding.fixedDenomOption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && !binding.flexibleAmountOption.isChecked) {
                binding.flexibleAmountOption.isChecked = true
            }

            checkResetButton()
        }

        binding.flexibleAmountOption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && !binding.fixedDenomOption.isChecked) {
                binding.fixedDenomOption.isChecked = true
            }

            checkResetButton()
        }

        updateGiftCardVisibility()
    }

    /** The gift card providers this build offers, by provider name, with their checkboxes. */
    private fun giftCardOptions(): List<Pair<String, CheckBox>> = buildList {
        add(GiftCardProviderType.CTX.name to binding.ctxOption)
        add(GiftCardProviderType.PiggyCards.name to binding.piggycardsOption)
        add(GiftCardProviderType.CardsRelay.name to binding.cardsrelayOption)
    }

    private fun providerTitle(provider: String): String = getString(
        when (provider) {
            GiftCardProviderType.PiggyCards.name -> R.string.piggycards_provider_name
            GiftCardProviderType.CardsRelay.name -> R.string.cardsrelay_provider_name
            else -> R.string.ctx_provider_name
        }
    )

    /** The provider's name over a smaller "Gift card" subtitle, as the Filters design shows. */
    private fun giftCardOptionLabel(title: String): CharSequence {
        val subtitle = getString(R.string.explore_payment_gift_card)
        return SpannableStringBuilder(title).append('\n').apply {
            val start = length
            append(subtitle)
            setSpan(
                TextAppearanceSpan(requireContext(), R.style.Caption_Secondary),
                start,
                length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun anyGiftCardOn() = giftCardOptions().any { (_, option) -> option.isChecked }

    private fun updateGiftCardVisibility() {
        val hasGiftCardOptions = anyGiftCardOn()
        val isMerchantScreen = viewModel.exploreTopic == ExploreTopic.Merchants

        // Only show gift card types for Merchants screen
        binding.giftCardTypesLabel.isVisible = hasGiftCardOptions && isMerchantScreen
        binding.giftCardTypes.isVisible = hasGiftCardOptions && isMerchantScreen

        val shouldHideSorting = (
            viewModel.filterMode.value == FilterMode.Online || viewModel.filterMode.value == FilterMode.All
            ) && !hasGiftCardOptions
        binding.sortByCard.isVisible = !shouldHideSorting
        binding.sortByLabel.isVisible = !shouldHideSorting
    }

    private fun setupSortByOptions() {
        sortOption = viewModel.appliedFilters.value.sortOption

        val sortOptions = mutableListOf(
            SortOption.Name
        )

        if (viewModel.filterMode.value != FilterMode.Online &&
            viewModel.filterMode.value != FilterMode.All &&
            viewModel.isLocationEnabled.value == true
        ) {
            sortOptions.add(SortOption.Distance)
        }

        if (viewModel.exploreTopic != ExploreTopic.ATMs) {
            sortOptions.add(SortOption.Discount)
        }

        if (sortOptions.size <= 1) {
            binding.sortByLabel.isVisible = false
            binding.sortByCard.isVisible = false
            return
        }

        // Some translations of this array are missing items - fall back to the enum name
        val sortOptionNames = resources.getStringArray(R.array.sort_by_options_names)
        val optionNames = sortOptions.map { option ->
            IconifiedViewItem(sortOptionNames.getOrElse(option.ordinal) { option.name })
        }
        this.sortOptions = sortOptions

        val shouldHideSorting = (
            viewModel.filterMode.value == FilterMode.Online || viewModel.filterMode.value == FilterMode.All
            ) && viewModel.exploreTopic != ExploreTopic.ATMs && !anyGiftCardOn()
        binding.sortByCard.isVisible = !shouldHideSorting
        binding.sortByLabel.isVisible = !shouldHideSorting

        val initialIndex = sortOptions.indexOf(sortOption)
        val adapter = RadioGroupAdapter(initialIndex) { _, optionIndex ->
            sortOption = sortOptions[optionIndex]
            checkResetButton()
        }
        binding.sortByFilter.setupRadioGroup(adapter, useDecorator = false)
        adapter.submitList(optionNames)
        sortByOptionsAdapter = adapter
    }

    private fun setupRadiusOptions() {
        binding.radiusLabel.isVisible = true
        binding.radiusCard.isVisible = true

        selectedRadiusOption = viewModel.appliedFilters.value.radius

        if (viewModel.isLocationEnabled.value == true) {
            binding.radiusFilter.isVisible = true
            binding.manageGpsView.root.isVisible = false
            binding.locationExplainerTxt.isVisible = false

            val optionNames = binding.root.resources.getStringArray(
                if (viewModel.isMetric) {
                    R.array.radius_filter_options_kilometers
                } else {
                    R.array.radius_filter_options_miles
                }
            ).map { IconifiedViewItem(it, "") }

            val radiusOption = selectedRadiusOption
            val adapter = RadioGroupAdapter(radiusOptions.indexOf(radiusOption)) { _, optionIndex ->
                selectedRadiusOption = radiusOptions[optionIndex]
                checkResetButton()
            }
            binding.radiusFilter.setupRadioGroup(adapter, useDecorator = false)
            adapter.submitList(optionNames)
            radiusOptionsAdapter = adapter
        } else {
            binding.radiusFilter.isVisible = false
            binding.manageGpsView.root.isVisible = true
            binding.locationExplainerTxt.isVisible = true
        }
    }

    private fun setTerritoryName(territory: String) {
        binding.locationLabel.isVisible = true
        binding.locationBtn.isVisible = true

        binding.locationName.text = territory.ifEmpty {
            if (viewModel.isLocationEnabled.value == true) {
                getString(R.string.explore_current_location)
            } else {
                getString(R.string.explore_all_states)
            }
        }

        selectedTerritory = territory
        checkResetButton()
    }

    private fun setupTerritoryFilter() {
        setTerritoryName(viewModel.appliedFilters.value.territory)
        lifecycleScope.launch { territoriesJob = async { viewModel.getTerritoriesWithPOIs().sorted() } }

        binding.locationBtn.setOnClickListener {
            val firstOption = if (viewModel.isLocationEnabled.value == true) {
                IconifiedViewItem(getString(R.string.explore_current_location), "", R.drawable.ic_current_location)
            } else {
                IconifiedViewItem(getString(R.string.explore_all_states))
            }

            // View-scoped: this awaits the territories job before showing a dialog against
            // requireActivity().
            viewLifecycleOwner.lifecycleScope.launch {
                val territories = territoriesJob?.await() ?: listOf()
                val allTerritories = listOf(firstOption) + territories.map { IconifiedViewItem(it) }

                val currentIndex = if (selectedTerritory.isEmpty()) {
                    0
                } else {
                    territories.indexOf(selectedTerritory) + 1
                }

                val dialogTitle = getString(R.string.explore_location)
                OptionPickerDialog(
                    dialogTitle,
                    allTerritories,
                    currentIndex,
                    useCheckMark = true
                ) { item, index, dialog ->
                    dialog.dismiss()
                    setTerritoryName(if (index == 0) "" else item.title)
                }.show(requireActivity())
            }
        }
    }

    private fun setupLocationPermission() {
        binding.locationSettingsLabel.isVisible = true
        binding.locationSettingsBtn.isVisible = true

        binding.locationStatus.text = getString(
            if (isLocationPermissionGranted) {
                R.string.explore_location_allowed
            } else {
                R.string.explore_location_denied
            }
        )

        binding.locationSettingsBtn.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                runLocationFlow(viewModel.exploreTopic, viewModel.exploreConfig, permissionRequestLauncher)
            }
        }

        binding.manageGpsView.managePermissionsBtn.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                runLocationFlow(viewModel.exploreTopic, viewModel.exploreConfig, permissionRequestLauncher)
            }
        }
    }

    private fun applyFilters() {
        var paymentFilter = ""
        var providerFilter = ""
        var denomOption = DenomOption.Both

        // Only apply payment and denomination filters for merchants
        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            // Determine payment method and provider based on selected options
            val options = giftCardOptions()
            val selectedProviders = options.filter { (_, option) -> option.isChecked }.map { (provider, _) -> provider }
            paymentFilter = when {
                !dashPaymentOn -> PaymentMethod.GIFT_CARD
                selectedProviders.isEmpty() -> PaymentMethod.DASH
                else -> ""
            }
            providerFilter = ProviderFilter.of(selectedProviders, options.map { (provider, _) -> provider })

            denomOption = if (binding.fixedDenomOption.isChecked && binding.flexibleAmountOption.isChecked) {
                DenomOption.Both
            } else if (binding.fixedDenomOption.isChecked) {
                DenomOption.Fixed
            } else {
                DenomOption.Flexible
            }
        }

        viewModel.setFilters(
            paymentFilter,
            selectedTerritory,
            selectedRadiusOption,
            sortOption,
            denomOption,
            providerFilter
        )

        // Only track filter events for merchants
        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            val hasGiftCardOptions = anyGiftCardOn()
            viewModel.trackFilterEvents(dashPaymentOn, hasGiftCardOptions)
        }
    }

    private fun checkResetButton() {
        var isEnabled = false

        // Only check payment and denomination options for merchants
        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            if (!dashPaymentOn || giftCardOptions().any { (_, option) -> !option.isChecked }) {
                isEnabled = true
            }

            if (!binding.flexibleAmountOption.isChecked || !binding.fixedDenomOption.isChecked) {
                isEnabled = true
            }
        }

        if (selectedTerritory.isNotEmpty()) {
            isEnabled = true
        }

        val currentSortOption = viewModel.appliedFilters.value.sortOption
        if (currentSortOption != ExploreViewModel.DEFAULT_SORT_OPTION) {
            isEnabled = true
        }

        if (selectedRadiusOption != ExploreViewModel.DEFAULT_RADIUS_OPTION) {
            isEnabled = true
        }

        binding.resetFiltersBtn.isEnabled = isEnabled
    }

    private fun resetFilters() {
        // Only reset payment and denomination options for merchants
        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            dashPaymentOn = true
            binding.dashOption.isChecked = true
            giftCardOptions().forEach { (_, option) -> option.isChecked = true }

            binding.flexibleAmountOption.isChecked = true
            binding.fixedDenomOption.isChecked = true
        }

        selectedTerritory = ""
        binding.locationName.text = if (viewModel.isLocationEnabled.value == true) {
            getString(R.string.explore_current_location)
        } else {
            getString(R.string.explore_all_states)
        }

        selectedRadiusOption = ExploreViewModel.DEFAULT_RADIUS_OPTION
        radiusOptionsAdapter?.selectedIndex = radiusOptions.indexOf(ExploreViewModel.DEFAULT_RADIUS_OPTION)

        sortOption = ExploreViewModel.DEFAULT_SORT_OPTION
        sortByOptionsAdapter?.selectedIndex = sortOptions.indexOf(sortOption)

        updateGiftCardVisibility()
        binding.resetFiltersBtn.isEnabled = false
    }
}
