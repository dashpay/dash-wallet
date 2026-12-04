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
import android.view.View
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
import org.dash.wallet.common.util.observe
import org.dash.wallet.features.exploredash.R
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.dash.wallet.features.exploredash.data.explore.model.SortOption
import org.dash.wallet.features.exploredash.databinding.DialogFiltersBinding
import org.dash.wallet.features.exploredash.ui.explore.DenomOption
import org.dash.wallet.features.exploredash.ui.explore.ExploreTopic
import org.dash.wallet.features.exploredash.ui.explore.ExploreViewModel
import org.dash.wallet.features.exploredash.ui.explore.FilterMode
import org.dash.wallet.features.exploredash.ui.extensions.isLocationPermissionGranted
import org.dash.wallet.features.exploredash.ui.extensions.openAppSettings
import org.dash.wallet.features.exploredash.ui.extensions.registerPermissionLauncher
import org.dash.wallet.features.exploredash.ui.extensions.runLocationFlow
import org.dash.wallet.features.exploredash.utils.exploreViewModels
import java.util.Locale

@AndroidEntryPoint
class FiltersDialog : OffsetDialogFragment(R.layout.dialog_filters) {
    companion object {
        private const val PICKED_COUNTRY_KEY = "picked_country"
        private const val COUNTRY_RESET_KEY = "country_reset"
    }

    override val backgroundStyle = R.style.PrimaryBackground

    private val radiusOptions = listOf(1, 5, 20, 50)
    private var selectedRadiusOption: Int = ExploreViewModel.DEFAULT_RADIUS_OPTION
    private var sortOption = ExploreViewModel.DEFAULT_SORT_OPTION
    private var selectedTerritory: String = ""
    private var countryNames: Map<String, String> = mapOf()
    private var isCountryShown = false

    private val isCountryFiltered: Boolean
        get() = viewModel.exploreTopic == ExploreTopic.Merchants &&
            (viewModel.filterMode.value == FilterMode.Online || viewModel.filterMode.value == FilterMode.All)

    // Only a country the user picked here is saved; the one shown by default is not a choice
    private var pickedCountry: String? = null
    private var isCountryReset = false
    private var dashPaymentOn: Boolean = true
    private var ctxPaymentOn: Boolean = true
    private var piggyCardsPaymentOn: Boolean = true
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
        pickedCountry = savedInstanceState?.getString(PICKED_COUNTRY_KEY)
        isCountryReset = savedInstanceState?.getBoolean(COUNTRY_RESET_KEY) ?: false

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
        setupCountryFilter()

        binding.applyButton.setOnClickListener {
            // A restored pick cannot be checked against the catalog yet: stay open rather than
            // close having silently skipped it
            if (pickedCountry != null && !viewModel.isCountryReadSettled) {
                return@setOnClickListener
            }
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
        // Initialize spending options based on current filter state
        val currentPayment = viewModel.appliedFilters.value.payment
        val currentProvider = viewModel.appliedFilters.value.provider

        // Determine the current state based on saved filters
        when {
            currentPayment.isEmpty() && currentProvider.isEmpty() -> {
                // No filters applied - show all options as selected
                dashPaymentOn = true
                ctxPaymentOn = true
                piggyCardsPaymentOn = true
            }
            currentPayment.isEmpty() && currentProvider == "CTX" -> {
                // Dash + CTX selected
                dashPaymentOn = true
                ctxPaymentOn = true
                piggyCardsPaymentOn = false
            }
            currentPayment.isEmpty() && currentProvider == "PiggyCards" -> {
                // Dash + PiggyCards selected
                dashPaymentOn = true
                ctxPaymentOn = false
                piggyCardsPaymentOn = true
            }
            currentPayment == PaymentMethod.DASH -> {
                // Only Dash is selected
                dashPaymentOn = true
                ctxPaymentOn = false
                piggyCardsPaymentOn = false
            }
            currentPayment == PaymentMethod.GIFT_CARD -> {
                // Gift card mode - check provider
                dashPaymentOn = false
                when (currentProvider) {
                    "CTX" -> {
                        ctxPaymentOn = true
                        piggyCardsPaymentOn = false
                    }
                    "PiggyCards" -> {
                        ctxPaymentOn = false
                        piggyCardsPaymentOn = true
                    }
                    else -> {
                        // No specific provider (both gift card providers selected)
                        ctxPaymentOn = true
                        piggyCardsPaymentOn = true
                    }
                }
            }
            else -> {
                // Default fallback
                dashPaymentOn = true
                ctxPaymentOn = true
                piggyCardsPaymentOn = true
            }
        }

        binding.dashOption.isChecked = dashPaymentOn
        binding.ctxOption.isChecked = ctxPaymentOn
        binding.piggycardsOption.isChecked = piggyCardsPaymentOn

        binding.dashOption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && !binding.ctxOption.isChecked && !binding.piggycardsOption.isChecked) {
                // At least one option must be selected
                binding.ctxOption.isChecked = true
                binding.piggycardsOption.isChecked = true
            }

            dashPaymentOn = isChecked
            updateGiftCardVisibility()
            checkResetButton()
        }

        binding.ctxOption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && !binding.dashOption.isChecked && !binding.piggycardsOption.isChecked) {
                // At least one option must be selected
                binding.dashOption.isChecked = true
            }

            ctxPaymentOn = isChecked
            updateGiftCardVisibility()
            checkResetButton()
        }

        binding.piggycardsOption.setOnCheckedChangeListener { _, isChecked ->
            if (!isChecked && !binding.dashOption.isChecked && !binding.ctxOption.isChecked) {
                // At least one option must be selected
                binding.dashOption.isChecked = true
            }

            piggyCardsPaymentOn = isChecked
            updateGiftCardVisibility()
            checkResetButton()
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

    private fun updateGiftCardVisibility() {
        val hasGiftCardOptions = ctxPaymentOn || piggyCardsPaymentOn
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
            ) && viewModel.exploreTopic != ExploreTopic.ATMs && !ctxPaymentOn && !piggyCardsPaymentOn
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PICKED_COUNTRY_KEY, pickedCountry)
        outState.putBoolean(COUNTRY_RESET_KEY, isCountryReset)
    }

    private fun setupCountryFilter() {
        viewModel.selectedCountry.observe(viewLifecycleOwner) {
            showCountry()
            checkResetButton()
        }
        viewModel.countries.observe(viewLifecycleOwner) { countries ->
            // With a single country there is nothing to choose between
            val isShown = isCountryFiltered && countries.size > 1
            isCountryShown = isShown
            binding.countryLabel.isVisible = isShown
            binding.countryBtn.isVisible = isShown
            countryNames = ExploreViewModel.countryNames(countries)
            // An empty list is the catalog not read yet (a restored dialog starts before the
            // first read), not proof that the pick is gone
            if (countries.isNotEmpty() && pickedCountry != null && pickedCountry !in countries) {
                pickedCountry = null
            }
            showCountry()
            checkResetButton()
        }

        binding.countryBtn.setOnClickListener {
            val names = countryNames
            val allCountries = getString(R.string.explore_all_countries)
            OptionPickerDialog(
                getString(R.string.explore_country),
                listOf(IconifiedViewItem(allCountries)) + names.keys.map { IconifiedViewItem(it) },
                names.values.indexOf(shownCountry) + 1,
                useCheckMark = true
            ) { item, _, dialog ->
                dialog.dismiss()
                // The picker's index counts within its search results, so the name identifies the pick.
                // Read now: the catalog may have dropped a country since the picker opened.
                val country = countryNames[item.title]
                if (country != null || item.title == allCountries) {
                    pickedCountry = country
                    isCountryReset = country == null
                    showCountry()
                    checkResetButton()
                }
            }.show(requireActivity())
        }
    }

    private val shownCountry: String
        get() = pickedCountry ?: if (isCountryReset) "" else viewModel.selectedCountry.value

    private fun showCountry() {
        val name = shownCountry.ifEmpty { null }?.let { Locale("", it).displayCountry }
            ?: getString(R.string.explore_all_countries)
        binding.countryName.text = name
        binding.countryBtn.contentDescription =
            getString(R.string.explore_country_selected, getString(R.string.explore_country), name)
    }

    private val hasCountryChoice: Boolean
        get() = isCountryShown &&
            (pickedCountry != null || (!isCountryReset && viewModel.chosenCountry.value != null))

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
            when {
                dashPaymentOn && !ctxPaymentOn && !piggyCardsPaymentOn -> {
                    // Only Dash selected
                    paymentFilter = PaymentMethod.DASH
                    providerFilter = ""
                }
                !dashPaymentOn && ctxPaymentOn && !piggyCardsPaymentOn -> {
                    // Only CTX selected
                    paymentFilter = PaymentMethod.GIFT_CARD
                    providerFilter = "CTX"
                }
                !dashPaymentOn && !ctxPaymentOn && piggyCardsPaymentOn -> {
                    // Only PiggyCards selected
                    paymentFilter = PaymentMethod.GIFT_CARD
                    providerFilter = "PiggyCards"
                }
                !dashPaymentOn && ctxPaymentOn && piggyCardsPaymentOn -> {
                    // Both gift card providers selected (no Dash)
                    paymentFilter = PaymentMethod.GIFT_CARD
                    providerFilter = "" // Empty means both providers
                }
                dashPaymentOn && ctxPaymentOn && !piggyCardsPaymentOn -> {
                    // Dash + CTX selected
                    paymentFilter = ""
                    providerFilter = "CTX"
                }
                dashPaymentOn && !ctxPaymentOn && piggyCardsPaymentOn -> {
                    // Dash + PiggyCards selected
                    paymentFilter = ""
                    providerFilter = "PiggyCards"
                }
                dashPaymentOn && ctxPaymentOn && piggyCardsPaymentOn -> {
                    // All three selected
                    paymentFilter = ""
                    providerFilter = ""
                }
                else -> {
                    // Fallback (should not happen)
                    paymentFilter = ""
                    providerFilter = ""
                }
            }

            denomOption = if (binding.fixedDenomOption.isChecked && binding.flexibleAmountOption.isChecked) {
                DenomOption.Both
            } else if (binding.fixedDenomOption.isChecked) {
                DenomOption.Fixed
            } else {
                DenomOption.Flexible
            }
        }

        // A pick the loaded catalog does not offer is not saved: its picker is hidden, so the
        // user could not see or change what would later narrow the results. Read from the view
        // model, which has the list before this dialog's observer has rebuilt its own copy
        val isPickOffered = pickedCountry != null && pickedCountry in viewModel.countries.value
        if (isPickOffered || isCountryReset) {
            viewModel.setCountry(pickedCountry)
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
            val hasGiftCardOptions = ctxPaymentOn || piggyCardsPaymentOn
            viewModel.trackFilterEvents(dashPaymentOn, hasGiftCardOptions)
        }
    }

    private fun checkResetButton() {
        var isEnabled = false

        // Only check payment and denomination options for merchants
        if (viewModel.exploreTopic == ExploreTopic.Merchants) {
            if (!dashPaymentOn || !ctxPaymentOn || !piggyCardsPaymentOn) {
                isEnabled = true
            }

            if (!binding.flexibleAmountOption.isChecked || !binding.fixedDenomOption.isChecked) {
                isEnabled = true
            }
        }

        if (selectedTerritory.isNotEmpty() || hasCountryChoice) {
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
            ctxPaymentOn = true
            binding.ctxOption.isChecked = true
            piggyCardsPaymentOn = true
            binding.piggycardsOption.isChecked = true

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

        // Also without the picker: a saved country the database no longer has is forgotten too
        if (isCountryFiltered) {
            pickedCountry = null
            isCountryReset = true
            showCountry()
        }

        updateGiftCardVisibility()
        binding.resetFiltersBtn.isEnabled = false
    }
}
