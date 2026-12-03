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

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.*
import androidx.paging.*
import com.google.firebase.FirebaseNetworkException
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.SingleLiveEvent
import org.dash.wallet.common.data.Status
import org.dash.wallet.common.services.NetworkStateInt
import org.dash.wallet.common.services.analytics.AnalyticsConstants
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.explore.ExploreDataSource
import org.dash.wallet.features.exploredash.data.explore.model.*
import org.dash.wallet.features.exploredash.repository.DataSyncStatusService
import org.dash.wallet.features.exploredash.services.UserLocation
import org.dash.wallet.features.exploredash.services.UserLocationStateInt
import org.dash.wallet.features.exploredash.ui.explore.ExploreViewModel.Companion.DEFAULT_RADIUS_OPTION
import org.dash.wallet.features.exploredash.ui.extensions.Const
import org.dash.wallet.features.exploredash.ui.extensions.isMetric
import org.dash.wallet.features.exploredash.utils.ExploreConfig
import org.slf4j.LoggerFactory
import java.text.Collator
import java.util.*
import javax.inject.Inject
import kotlin.String
import kotlin.math.max
import kotlin.math.min

enum class ExploreTopic {
    Merchants, ATMs, Faucet
}

enum class FilterMode {
    All,
    Online,
    Nearby,
    Buy,
    Sell,
    BuySell
}

enum class ScreenState {
    SearchResults,
    MerchantLocations,
    DetailsGrouped,
    Details
}

enum class DenomOption {
    Fixed,
    Flexible,
    Both
}

data class FilterOptions(
    val query: String,
    val territory: String,
    val payment: String,
    val denominationType: DenomOption,
    val sortOption: SortOption,
    val radius: Int, // Can be miles or kilometers, see isMetric
    val provider: String = "",
    val isUserSetSort: Boolean = false // Track if sort was explicitly set by user
) {
    companion object {
        val DEFAULT = FilterOptions(
            "",
            "",
            "",
            DenomOption.Both,
            SortOption.Name,
            DEFAULT_RADIUS_OPTION,
            "",
            false
        )
    }
}

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class ExploreViewModel @Inject constructor(
    private val exploreData: ExploreDataSource,
    private val locationProvider: UserLocationStateInt,
    private val syncStatusService: DataSyncStatusService,
    private val networkState: NetworkStateInt,
    val exploreConfig: ExploreConfig,
    private val analyticsService: AnalyticsService
) : ViewModel() {
    companion object {
        const val QUERY_DEBOUNCE_VALUE = 300L
        const val PAGE_SIZE = 100
        const val MAX_ITEMS_IN_MEMORY = 300
        const val MIN_ZOOM_LEVEL = 8f
        const val DEFAULT_RADIUS_OPTION = 20
        const val MAX_MARKERS = 100
        val DEFAULT_SORT_OPTION = SortOption.Name

        // Localized country name to ISO code, in the order the names sort in that language
        internal fun countryNames(countries: List<String>, locale: Locale = Locale.getDefault()): Map<String, String> =
            countries.associateBy { Locale("", it).getDisplayCountry(locale) }.toSortedMap(Collator.getInstance(locale))

        private val log = LoggerFactory.getLogger(ExploreViewModel::class.java)

        // Session-only memory for filter modes (not persisted)
        private var lastSelectedMerchantFilterMode: FilterMode? = null
        private var lastSelectedAtmFilterMode: FilterMode? = null
    }

    private val workerJob = SupervisorJob()
    private val viewModelWorkerScope = CoroutineScope(Dispatchers.IO + workerJob)
    var isDialogDismissedOnCancel = false
    val recenterMapCallback = SingleLiveEvent<Unit>()
    private var boundedFilterJob: Job? = null
    private var pagingFilterJob: Job? = null
    private var allMerchantLocationsJob: Job? = null
    private var catalogJob: Job? = null
    private var countJob: Job? = null
    private val catalogGeneration = MutableStateFlow(0)
    val isMetric = Locale.getDefault().isMetric

    var exploreTopic = ExploreTopic.Merchants
        private set
    var previousCameraGeoBounds = GeoBounds.noBounds
    var previousZoomLevel: Float = -1.0f
    private var lastResolvedAddress: GeoBounds? = null
    private var _currentUserLocation: MutableStateFlow<UserLocation?> = MutableStateFlow(null)
    val currentUserLocation = _currentUserLocation.asLiveData()

    // In meters
    val radius: Double
        get() = if (isMetric) {
            _appliedFilters.value.radius * Const.METERS_IN_KILOMETER
        } else {
            _appliedFilters.value.radius * Const.METERS_IN_MILE
        }

    // Bounded only by selected radius
    private var radiusBounds: GeoBounds? = null

    // Bounded by min(screen edges, selected radius)
    private val _searchBounds = MutableStateFlow<GeoBounds?>(null)
    var searchBounds: GeoBounds?
        get() = _searchBounds.value
        set(value) {
            value?.let {
                if (_isLocationEnabled.value != true || value.zoomLevel > MIN_ZOOM_LEVEL) {
                    _searchBounds.value = ceilByRadius(value, radius)
                }
            }
        }

    private val _filterMode = MutableStateFlow(FilterMode.Online)

    // Need a mediator here because flow.asLiveData() doesn't play well with liveData.value
    var filterMode: LiveData<FilterMode> =
        MediatorLiveData<FilterMode>().apply { addSource(_filterMode.asLiveData(), this::setValue) }

    private var nearestLocation: SearchResult? = null

    private val _allMerchantLocations = MutableLiveData<List<Merchant>>()
    val allMerchantLocations: LiveData<List<Merchant>>
        get() = _allMerchantLocations

    private val _physicalSearchResults = MutableLiveData<List<SearchResult>>()
    val physicalSearchResults: LiveData<List<SearchResult>>
        get() = _physicalSearchResults

    private val _pagingSearchResults = MutableLiveData<PagingData<SearchResult>>()
    val pagingSearchResults: LiveData<PagingData<SearchResult>>
        get() = _pagingSearchResults

    private val _pagingSearchResultsCount = MutableLiveData<Int>()
    val pagingSearchResultsCount: LiveData<Int>
        get() = _pagingSearchResultsCount

    private val _searchLocationName = MutableLiveData<String>()
    val searchLocationName: LiveData<String>
        get() = _searchLocationName

    private val _selectedItem = MutableStateFlow<SearchResult?>(null)
    val selectedItem: StateFlow<SearchResult?>
        get() = _selectedItem.asStateFlow()

    private val _isLocationEnabled = MutableLiveData(false)
    val isLocationEnabled: LiveData<Boolean>
        get() = _isLocationEnabled

    // Store separate FilterOptions for each FilterMode to preserve settings when switching
    private val filterOptionsMap = mutableMapOf<FilterMode, FilterOptions>()

    private val _appliedFilters = MutableStateFlow(FilterOptions.DEFAULT)
    val appliedFilters: StateFlow<FilterOptions>
        get() = _appliedFilters

    private val _screenState = MutableLiveData(ScreenState.SearchResults)
    val screenState: LiveData<ScreenState>
        get() = _screenState

    var syncStatus: LiveData<Resource<Double>> =
        MediatorLiveData<Resource<Double>>().apply {
            // combine connectivity, sync status and if the last error was observed
            val connectivityLiveData = networkState.isConnected.asLiveData()
            val syncStatusLiveData = syncStatusService.getSyncProgressFlow().asLiveData()
            val observedLastErrorLiveData = syncStatusService.hasObservedLastError().asLiveData()

            fun setSyncStatus(isOnline: Boolean, progress: Resource<Double>, observedLastError: Boolean) {
                value = when {
                    progress.exception != null -> {
                        if (!observedLastError) {
                            progress
                        } else {
                            Resource.success(100.0) // hide errors if already observed
                        }
                    }
                    progress.status == Status.LOADING && !isOnline -> {
                        if (!observedLastError) {
                            Resource.error(FirebaseNetworkException("network is offline"))
                        } else {
                            Resource.success(100.0) // hide errors if already observed
                        }
                    }
                    else -> progress
                }
            }
            addSource(observedLastErrorLiveData) { hasObservedLastError ->
                if (connectivityLiveData.value != null && syncStatusLiveData.value != null) {
                    setSyncStatus(connectivityLiveData.value!!, syncStatusLiveData.value!!, hasObservedLastError)
                }
            }
            addSource(syncStatusLiveData) { progress ->
                if (connectivityLiveData.value != null && observedLastErrorLiveData.value != null) {
                    setSyncStatus(connectivityLiveData.value!!, progress, observedLastErrorLiveData.value!!)
                }
            }
            addSource(connectivityLiveData) { isOnline ->
                if (syncStatusLiveData.value != null && observedLastErrorLiveData.value != null) {
                    setSyncStatus(isOnline, syncStatusLiveData.value!!, observedLastErrorLiveData.value!!)
                }
            }
        }

    private val excludedCountriesForPiggyCards = listOf("RU", "CU")

    // GPS-based country detection (higher priority)
    private val gpsCountryFlow: Flow<String?> = _isLocationEnabled.asFlow()
        .flatMapLatest { locationEnabled ->
            if (locationEnabled) {
                flow {
                    try {
                        val countryFromGPS = locationProvider.getCountryCodeFromLocation()
                        if (countryFromGPS.isNotBlank()) {
                            emit(countryFromGPS)
                        } else {
                            emit(null)
                        }
                    } catch (e: SecurityException) {
                        emit(null) // Location permissions not granted
                    } catch (e: Exception) {
                        emit(null) // GPS location failed
                    }
                }.flowOn(Dispatchers.IO) // Run GPS location fetching on IO dispatcher
            } else {
                flowOf(null) // Location not enabled
            }
        }

    // IP-based country detection (lower priority, fallback)
    private val ipCountryFlow: Flow<String?> = networkState.observeCountryFromIP()
        .map { it.takeIf { country -> country.isNotBlank() } }
        .flowOn(Dispatchers.IO) // Run IP detection on IO dispatcher

    // Combined location with GPS priority over IP
    val location: StateFlow<String> = combine(
        gpsCountryFlow,
        ipCountryFlow
    ) { gpsCountry, ipCountry ->
        // GPS takes priority, fall back to IP, then default locale
        log.info("country: $gpsCountry, $ipCountry")
        gpsCountry ?: ipCountry ?: Locale.getDefault().country
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = Locale.getDefault().country
    )

    private val _countries = MutableStateFlow<List<String>>(listOf())
    val countries: StateFlow<List<String>>
        get() = _countries

    val chosenCountry: StateFlow<String?> = exploreConfig.selectedCountry
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // No country means merchants of every country; a picked one counts while the database has it
    val selectedCountry: StateFlow<String> = combine(_countries, chosenCountry) { available, chosen ->
        chosen?.takeIf { it in available }.orEmpty()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** False until a first read of the countries has ended: an empty list before that is not an answer. */
    var isCountryReadSettled = false
        private set

    private suspend fun reloadCountries() {
        try {
            _countries.value = exploreData.getMerchantCountries()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            // The previous list stays; this collector also restarts the lists and must survive
            log.error("failed to read the merchant countries", ex)
        }
        isCountryReadSettled = true
    }

    // Nearby is scoped by the user's location instead
    private fun getCountryFilter(mode: FilterMode): String {
        return if (mode == FilterMode.Online || mode == FilterMode.All) selectedCountry.value else ""
    }

    /** The country the current list is narrowed to, or blank when it shows every country. */
    val appliedCountry: String
        get() = if (exploreTopic == ExploreTopic.Merchants) getCountryFilter(_filterMode.value) else ""

    // null forgets the choice, so every country shows again
    fun setCountry(country: String?) {
        viewModelScope.launch { exploreConfig.setSelectedCountry(country) }
    }

    private fun getExcludeProvider(merchant: Merchant): String {
        return if (merchant.supportsPiggyCards) getExcludeProvider() else GiftCardProviderType.PiggyCards.name
    }

    private fun getExcludeProvider(): String {
        return if (location.value in excludedCountriesForPiggyCards) {
            GiftCardProviderType.PiggyCards.name
        } else {
            ""
        }
    }

    // Used for the list of search results
    private val pagingSearchFlow: Flow<PagingData<SearchResult>> =
        combine(
            _appliedFilters.debounce(QUERY_DEBOUNCE_VALUE),
            location, // React to location changes for filtering
            selectedCountry,
            catalogGeneration
        ) { filters, _, _, _ -> filters }
            .flatMapLatest { filters ->
                _filterMode
                    .flatMapLatest { mode -> onceResultsAreShown().map { mode } }
                    .flatMapLatest { mode ->
                        clearSearchResults()
                        _searchBounds
                            .filter { mode != FilterMode.Nearby || _isLocationEnabled.value == true }
                            .map { transformBounds(it, mode) }
                            .flatMapLatest { bounds ->
                                getPagingFlow(filters, mode, bounds)
                                    .cachedIn(viewModelScope)
                            }
                    }
            }

    // Used for the map - combine both _filterMode and _appliedFilters so either can restart the flow
    val boundedSearchFlow: Flow<List<SearchResult>> =
        combine(
            _filterMode.filterNot { it == FilterMode.Online },
            _appliedFilters.debounce(QUERY_DEBOUNCE_VALUE),
            _searchBounds.filterNotNull(),
            selectedCountry,
            catalogGeneration
        ) { mode, filters, bounds, _, _ ->
            Triple(mode, filters, bounds)
        }.flatMapLatest { (mode, filters, bounds) ->
            onceResultsAreShown().flatMapLatest { getBoundedFlow(filters, mode, bounds) }
        }

    // A change made while details are open is applied when the results are shown again, not dropped
    private fun onceResultsAreShown(): Flow<ScreenState> =
        _screenState.asFlow().filter { it == ScreenState.SearchResults }.take(1)

    fun init(exploreTopic: ExploreTopic) {
        if (this.exploreTopic != exploreTopic) {
            clearSearchResults()
        }

        this.exploreTopic = exploreTopic

        // Lists are read again only when a sync has replaced the database: a reload clears the
        // list and scrolls it to the top, which a sync that found nothing new must not do.
        this.catalogJob?.cancel()
        this.catalogJob = syncStatusService.getSyncProgressFlow()
            .map { it.status == Status.SUCCESS }
            .distinctUntilChanged()
            .combine(syncStatusService.getCatalogGeneration()) { _, generation -> generation }
            .onEach { generation ->
                reloadCountries()
                catalogGeneration.value = generation
            }
            .launchIn(viewModelWorkerScope)

        this.pagingFilterJob?.cancel(CancellationException())
        this.pagingFilterJob = pagingSearchFlow
            .distinctUntilChanged()
            .onEach(_pagingSearchResults::postValue)
            .onEach { countPagedResults() }
            .launchIn(viewModelWorkerScope)

        _isLocationEnabled.observeForever { locationEnabled ->
            this.boundedFilterJob?.cancel(CancellationException())

            if (locationEnabled) {
                this.boundedFilterJob = boundedSearchFlow
                    // .distinctUntilChanged()
                    .onEach { list ->
                        list.forEach {
                            if (it is Merchant) {
                                it.physicalAmount = 1
                            }

                            val userLat = _currentUserLocation.value?.latitude
                            val userLng = _currentUserLocation.value?.longitude
                            it.distance = calculateDistance(it, userLat, userLng)
                        }
                        _physicalSearchResults.postValue(list)
                    }
                    .launchIn(viewModelWorkerScope)
            }
            // Right now we don't show the map at all while location is disabled
        }

        _searchBounds
            .filterNotNull()
            .filter {
                val lastResolved = lastResolvedAddress
                isLocationEnabled.value == true &&
                    it.zoomLevel > MIN_ZOOM_LEVEL && (
                    _appliedFilters.value.territory.isEmpty() == true ||
                        lastResolved == null ||
                        locationProvider.distanceBetweenCenters(lastResolved, it) > radius / 2
                    )
            }
            .onEach(::resolveAddress)
            .launchIn(viewModelWorkerScope)

        _appliedFilters
            .distinctUntilChangedBy { it.territory }
            .onEach { filter ->
                when {
                    filter.territory.isNotEmpty() -> _searchLocationName.postValue(filter.territory)
                    lastResolvedAddress != null -> resolveAddress(lastResolvedAddress!!)
                    else -> _searchLocationName.postValue("")
                }
            }
            .launchIn(viewModelWorkerScope)
    }

    fun onExitSearch() {
        this.boundedFilterJob?.cancel(CancellationException())
        this.pagingFilterJob?.cancel(CancellationException())
        clearFilters()
        resetFilterMode()
        clearFilterModeMemory()
        _searchLocationName.value = ""
    }

    fun clearFilterModeMemory() {
        lastSelectedMerchantFilterMode = null
        lastSelectedAtmFilterMode = null
        filterOptionsMap.clear()
    }

    fun setFilterMode(mode: FilterMode) {
        logFilterChange(mode)

        if (_filterMode.value != mode) {
            val previousMode = _filterMode.value
            val currentQuery = _appliedFilters.value.query // Preserve current query globally

            // Save current FilterOptions for the previous mode
            filterOptionsMap[previousMode] = _appliedFilters.value

            _filterMode.value = mode

            // Save the selected filter mode in session memory
            saveLastSelectedFilterMode(mode)

            // Restore FilterOptions for the new mode, or create defaults if none exist
            val savedFilters = filterOptionsMap[mode]
            if (savedFilters != null) {
                // Restore saved FilterOptions for this mode but keep the current query global
                _appliedFilters.value = savedFilters.copy(query = currentQuery)
            } else {
                // No saved filters for this mode, set up clean defaults with appropriate sort option
                val defaultSortOption = when (mode) {
                    FilterMode.Nearby -> SortOption.Distance
                    FilterMode.Online -> SortOption.Name
                    FilterMode.All -> SortOption.Name
                    else -> SortOption.Name
                }

                // Start with completely clean FilterOptions.DEFAULT and only preserve query and update sort
                val cleanDefaults = FilterOptions.DEFAULT.copy(
                    query = currentQuery, // Preserve global query
                    sortOption = defaultSortOption,
                    isUserSetSort = false
                )

                _appliedFilters.value = cleanDefaults
            }
        }
    }

    fun submitSearchQuery(query: String) {
        _appliedFilters.update { current ->
            val newFilters = current.copy(query = query)

            // Save the updated FilterOptions to the map for the current filter mode
            filterOptionsMap[_filterMode.value] = newFilters

            newFilters
        }
    }

    fun setFilters(
        paymentFilter: String,
        selectedTerritory: String,
        selectedRadiusOption: Int,
        sortOption: SortOption,
        denomOption: DenomOption,
        providerFilter: String = ""
    ) {
        _appliedFilters.update { current ->
            val newFilters = current.copy(
                territory = selectedTerritory,
                payment = paymentFilter,
                denominationType = denomOption,
                sortOption = sortOption,
                radius = selectedRadiusOption,
                provider = providerFilter,
                isUserSetSort = true // Mark as user-set since this comes from the filters screen
            )

            // Save the updated FilterOptions to the map for the current filter mode
            filterOptionsMap[_filterMode.value] = newFilters

            newFilters
        }
    }

    suspend fun getTerritoriesWithPOIs(): List<String> {
        return if (exploreTopic == ExploreTopic.Merchants) {
            exploreData.getMerchantTerritories().filter { it.isNotEmpty() }
        } else {
            exploreData.getAtmTerritories().filter { it.isNotEmpty() }
        }
    }

    suspend fun openMerchantDetails(merchant: Merchant, isGrouped: Boolean = false) {
        merchant.merchantId?.let { id ->
            val providers = exploreData.getGiftCardProvidersFor(id)
            // Filter out excluded providers based on location
            val excludeProvider = getExcludeProvider(merchant)
            merchant.giftCardProviders = if (excludeProvider.isNotBlank()) {
                providers.filter { !it.provider.equals(excludeProvider, ignoreCase = true) }
            } else {
                providers
            }
        }

        _selectedItem.value = merchant

        if (isGrouped) {
            // The Online tab lists a merchant's online listing, so there is no nearest physical
            // location to resolve and the details screen never offers the all-locations list for
            // it. Open details directly, even for chains whose grouped row counts many physical
            // locations; otherwise, with location disabled or a territory selected, the tap would
            // land on the all-locations screen instead.
            if (_filterMode.value == FilterMode.Online || canShowNearestLocation(merchant)) {
                // Opening details screen
                nearestLocation = merchant
                _screenState.postValue(ScreenState.DetailsGrouped)
            } else {
                // Opening all merchant locations screen
                openAllMerchantLocations(merchant.merchantId!!, merchant.source!!)
            }
        } else {
            _screenState.postValue(ScreenState.Details)
        }
    }

    fun openAtmDetails(atm: Atm) {
        analyticsService.logEvent(AnalyticsConstants.Explore.SELECT_ATM_LOCATION, mapOf())
        _selectedItem.value = atm
        _screenState.postValue(ScreenState.Details)
    }

    fun openSearchResults() {
        nearestLocation = null
        _selectedItem.value = null
        _screenState.postValue(ScreenState.SearchResults)
        _allMerchantLocations.postValue(listOf())
        this.allMerchantLocationsJob?.cancel()
    }

    suspend fun onMapMarkerSelected(id: Int) {
        val item = _allMerchantLocations.value?.firstOrNull { it.id == id }
            ?: _physicalSearchResults.value?.firstOrNull { it.id == id }
        item?.let {
            if (item is Merchant) {
                openMerchantDetails(item)
            } else {
                openAtmDetails(item as Atm)
            }
        }
    }

    /**
     * The radius to query the merchant's locations with, as a flow because it can arrive late.
     *
     * Outside Nearby mode every location is shown, so the query is unbounded. In Nearby mode the
     * radius normally follows the map. Without map bounds it follows the user's own location,
     * which [monitorUserLocation] marks as enabled before the first fix has landed: the query
     * starts unbounded so the screen is never stuck empty, then narrows once a location is known.
     */
    private fun observeRadiusBounds(bounds: GeoBounds): Flow<GeoBounds> =
        // Location can be granted while this screen is already open: onResume calls
        // monitorUserLocation(), which writes _isLocationEnabled but not _searchBounds, so
        // keying on the bounds alone would leave a Nearby query unbounded for good.
        _isLocationEnabled.asFlow()
            .distinctUntilChanged()
            .flatMapLatest { locationEnabled -> radiusBoundsFor(bounds, locationEnabled) }

    private fun radiusBoundsFor(bounds: GeoBounds, locationEnabled: Boolean): Flow<GeoBounds> {
        if (!locationEnabled || _filterMode.value != FilterMode.Nearby) {
            return flowOf(GeoBounds.noBounds)
        }

        if (bounds != GeoBounds.noBounds) {
            return flowOf(locationProvider.getRadiusBounds(bounds.centerLat, bounds.centerLng, radius))
        }

        // The seeded noBounds is a placeholder, not a map center: centering a radius on it would
        // query a radius around latitude/longitude (0, 0).
        val knownLocation = _currentUserLocation.value

        return if (knownLocation != null) {
            flowOf(locationProvider.getRadiusBounds(knownLocation.latitude, knownLocation.longitude, radius))
        } else {
            flow {
                emit(GeoBounds.noBounds)
                val firstFix = _currentUserLocation.filterNotNull().first()
                emit(locationProvider.getRadiusBounds(firstFix.latitude, firstFix.longitude, radius))
            }
        }
    }

    fun openAllMerchantLocations(merchantId: String?, source: String) {
        // The screen state is resolved on the first emission instead of here: a merchant whose
        // locations carry no address at all has nothing to pick from, and is sent to its details
        // screen rather than to a picker full of blank rows.
        var screenStateResolved = false
        this.allMerchantLocationsJob?.cancel()
        this.allMerchantLocationsJob = _searchBounds
            // The Google Map camera callback is the only writer of searchBounds. On devices
            // without Google Play Services the map never initializes, so the value stays null
            // and this flow would never emit, leaving the locations screen permanently blank.
            // Seed with noBounds in that case; the Nearby branch below must not treat the
            // seeded noBounds as a map center.
            .onStart { if (_searchBounds.value == null) emit(GeoBounds.noBounds) }
            .filterNotNull()
            .flatMapLatest { bounds -> observeRadiusBounds(bounds) }
            .distinctUntilChanged()
            .flatMapLatest { radiusBounds ->
                val limitResults = _isLocationEnabled.value != true ||
                    _appliedFilters.value.territory.isNotEmpty() == true
                val limit = if (limitResults) 100 else -1
                exploreData.observeMerchantLocations(
                    merchantId!!,
                    source,
                    _appliedFilters.value.territory,
                    "",
                    DenomOption.Both,
                    "",
                    radiusBounds,
                    limit
                )
            }
            .onEach { locations ->
                val location = currentUserLocation.value
                val sorted = if (isLocationEnabled.value == true && location != null) {
                    locations.sortedBy {
                        it.distance = calculateDistance(it, location.latitude, location.longitude)
                        it.distance
                    }
                } else {
                    locations.sortedBy { it.getDisplayAddress(", ") }
                }
                _allMerchantLocations.postValue(sorted)

                if (!screenStateResolved) {
                    screenStateResolved = true
                    // A location is only worth picking if it can be told apart from the others.
                    // Some explore records carry coordinates but no street, city or territory.
                    val hasSelectableLocation = sorted.any { it.getDisplayAddress(", ").isNotBlank() }

                    if (hasSelectableLocation) {
                        _screenState.postValue(ScreenState.MerchantLocations)
                    } else {
                        (_selectedItem.value as? Merchant)?.let { nearestLocation = it }
                        _screenState.postValue(ScreenState.DetailsGrouped)
                    }
                }
            }
            .launchIn(viewModelWorkerScope)
    }

    fun canShowNearestLocation(item: SearchResult? = null): Boolean {
        val nearest = item ?: nearestLocation
        // Cannot show nearest location if there are more than 1 in group and location is disabled
        return (nearest is Merchant && nearest.physicalAmount <= 1) ||
            (isLocationEnabled.value == true && _appliedFilters.value.territory.isEmpty() == true)
    }

    fun backFromMerchantLocation() {
        if (screenState.value == ScreenState.Details) {
            _screenState.postValue(ScreenState.MerchantLocations)
        }
    }

    fun backFromAllMerchantLocations() {
        val openedLocation = nearestLocation

        if (screenState.value == ScreenState.MerchantLocations && openedLocation is Merchant) {
            viewModelScope.launch {
                openMerchantDetails(openedLocation, true)
            }
        }
    }

    fun monitorUserLocation() {
        _isLocationEnabled.value = true

        viewModelScope.launch { locationProvider.observeUpdates().collect { _currentUserLocation.value = it } }
    }

    fun clearFilters() {
        _appliedFilters.value = FilterOptions.DEFAULT
    }

    fun updateSelectedItem(item: SearchResult) {
        // Filter providers if it's a merchant
        if (item is Merchant && item.giftCardProviders.isNotEmpty()) {
            val excludeProvider = getExcludeProvider(item)
            if (excludeProvider.isNotBlank()) {
                item.giftCardProviders = item.giftCardProviders.filter {
                    !it.provider.equals(excludeProvider, ignoreCase = true)
                }
            }
        }
        _selectedItem.value = item
    }

    suspend fun isInfoShown(): Boolean =
        exploreConfig.get(ExploreConfig.HAS_INFO_SCREEN_BEEN_SHOWN) ?: false

    suspend fun setIsInfoShown(isShown: Boolean) {
        exploreConfig.set(ExploreConfig.HAS_INFO_SCREEN_BEEN_SHOWN, isShown)
    }

    fun getLastSelectedFilterMode(): FilterMode? {
        return when (exploreTopic) {
            ExploreTopic.Merchants -> lastSelectedMerchantFilterMode
            ExploreTopic.ATMs -> lastSelectedAtmFilterMode
            else -> lastSelectedMerchantFilterMode // Default fallback
        }
    }

    fun saveLastSelectedFilterMode(mode: FilterMode) {
        when (exploreTopic) {
            ExploreTopic.Merchants -> lastSelectedMerchantFilterMode = mode
            ExploreTopic.ATMs -> lastSelectedAtmFilterMode = mode
            else -> lastSelectedMerchantFilterMode = mode // Default fallback
        }
    }

    private fun clearSearchResults() {
        _pagingSearchResults.postValue(PagingData.from(listOf()))
        _physicalSearchResults.postValue(listOf())
    }

    private fun getBoundedFlow(
        filters: FilterOptions,
        filterMode: FilterMode,
        bounds: GeoBounds
    ): Flow<List<SearchResult>> {
        return if (exploreTopic == ExploreTopic.Merchants) {
            exploreData.observePhysicalMerchants(
                filters.query,
                filters.territory,
                filters.payment,
                filters.denominationType,
                filters.provider,
                bounds,
                getExcludeProvider(),
                getCountryFilter(filterMode)
            )
        } else {
            val types = getAtmTypes(filterMode)
            exploreData.observePhysicalAtms(filters.query, filters.territory, types, bounds)
        }
    }

    private fun getPagingFlow(
        filters: FilterOptions,
        filterMode: FilterMode,
        bounds: GeoBounds
    ): Flow<PagingData<SearchResult>> {
        val userLat = currentUserLocation.value?.latitude
        val userLng = currentUserLocation.value?.longitude
        val canSortByDistance = _filterMode.value != FilterMode.Online &&
            _isLocationEnabled.value == true &&
            userLat != null &&
            userLng != null
        val currentSortOption = filters.sortOption
        val sortOption = if (currentSortOption != SortOption.Distance) {
            currentSortOption
        } else if (canSortByDistance) {
            SortOption.Distance
        } else {
            SortOption.Name
        }
        val onlineFirst = _isLocationEnabled.value != true

        val pagerConfig = PagingConfig(pageSize = PAGE_SIZE, enablePlaceholders = false, maxSize = MAX_ITEMS_IN_MEMORY)

        @Suppress("UNCHECKED_CAST")
        return if (exploreTopic == ExploreTopic.Merchants) {
            Pager(pagerConfig) {
                val type = getMerchantType(filterMode)
                exploreData.observeMerchantsPaging(
                    filters.query,
                    filters.territory,
                    type,
                    filters.payment,
                    filters.denominationType,
                    filters.provider,
                    bounds,
                    sortOption,
                    userLat ?: 0.0,
                    userLng ?: 0.0,
                    onlineFirst,
                    getCountryFilter(filterMode),
                    location.value.ifBlank { Locale.getDefault().country }
                )
            }.flow.map { data ->
                val excludeProvider = getExcludeProvider()
                data.filter { it.merchant != null }
                    .filter { merchantInfo ->
                        // Filter out merchants that only have excluded providers
                        if (excludeProvider.isBlank()) {
                            true
                        } else {
                            val merchant = merchantInfo.merchant!!
                            merchant.merchantId?.let { id ->
                                val providers = exploreData.getGiftCardProvidersFor(id)
                                // Keep merchant if it has at least one provider that's not the excluded one
                                providers.any { !it.provider.equals(excludeProvider, ignoreCase = true) }
                            } ?: true
                        }
                    }
                    .map {
                        it.merchant!!.apply {
                            this.physicalAmount = it.physicalAmount ?: 0
                            this.distance = calculateDistance(this, userLat, userLng)
                        }
                    }
            }
        } else {
            Pager(pagerConfig) {
                val types = getAtmTypes(filterMode)
                exploreData.observeAtmsPaging(
                    filters.query,
                    filters.territory,
                    types,
                    bounds,
                    canSortByDistance && filters.sortOption == SortOption.Distance,
                    userLat ?: 0.0,
                    userLng ?: 0.0
                )
            }.flow.map { data -> data.map { it.apply { distance = calculateDistance(it, userLat, userLng) } } }
        } as Flow<PagingData<SearchResult>>
    }

    private fun countPagedResults() {
        val bounds = radiusBounds

        countJob?.cancel()
        countJob = viewModelWorkerScope.launch {
            val radiusBounds = bounds?.let {
                locationProvider.getRadiusBounds(
                    bounds.centerLat,
                    bounds.centerLng,
                    radius
                )
            }
            val result = if (exploreTopic == ExploreTopic.Merchants) {
                val mode = filterMode.value ?: FilterMode.Online
                val type = getMerchantType(mode)
                exploreData.getMerchantsResultCount(
                    _appliedFilters.value.query,
                    _appliedFilters.value.territory,
                    type,
                    _appliedFilters.value.payment,
                    _appliedFilters.value.denominationType,
                    _appliedFilters.value.provider,
                    radiusBounds ?: GeoBounds.noBounds,
                    getCountryFilter(mode)
                )
            } else {
                val types = getAtmTypes(filterMode.value ?: FilterMode.All)
                exploreData.getAtmsResultsCount(
                    _appliedFilters.value.query,
                    types,
                    _appliedFilters.value.territory,
                    radiusBounds ?: GeoBounds.noBounds
                )
            }
            _pagingSearchResultsCount.postValue(result)
        }
    }

    private fun resetFilterMode() {
        val defaultMode = if (exploreTopic == ExploreTopic.Merchants) {
            FilterMode.Online
        } else {
            FilterMode.All
        }

        if (defaultMode != _filterMode.value) {
            clearSearchResults()
        }

        _filterMode.value = defaultMode
    }

    private fun getMerchantType(filterMode: FilterMode): String {
        return when (filterMode) {
            FilterMode.Online -> MerchantType.ONLINE
            FilterMode.Nearby -> MerchantType.PHYSICAL
            else -> MerchantType.BOTH
        }
    }

    private fun getAtmTypes(filterMode: FilterMode): List<String> {
        return when (filterMode) {
            FilterMode.Buy -> listOf(AtmType.BUY, AtmType.BOTH, "")
            FilterMode.Sell -> listOf(AtmType.SELL, AtmType.BOTH)
            FilterMode.BuySell -> listOf(AtmType.BOTH)
            else -> listOf(AtmType.BUY, AtmType.SELL, AtmType.BOTH, "")
        }
    }

    private fun ceilByRadius(original: GeoBounds, radius: Double): GeoBounds {
        val inRadius = locationProvider.getRadiusBounds(original.centerLat, original.centerLng, radius)

        return GeoBounds(
            min(original.northLat, inRadius.northLat),
            min(original.eastLng, inRadius.eastLng),
            max(original.southLat, inRadius.southLat),
            max(original.westLng, inRadius.westLng),
            original.centerLat,
            original.centerLng,
            original.zoomLevel
        )
    }

    private fun resolveAddress(bounds: GeoBounds) {
        lastResolvedAddress = bounds
        val address = locationProvider.getCurrentLocationAddress(bounds.centerLat, bounds.centerLng)
        address?.let {
            val name = "${address.country}, ${address.city}"
            _searchLocationName.postValue(name)
        }
    }

    private fun calculateDistance(item: SearchResult, userLat: Double?, userLng: Double?): Double {
        return if (
            item.type != MerchantType.ONLINE && _isLocationEnabled.value == true && userLat != null && userLng != null
        ) {
            locationProvider.distanceBetween(userLat, userLng, item.latitude ?: 0.0, item.longitude ?: 0.0)
        } else {
            Double.NaN
        }
    }

    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    internal fun setPhysicalResults(results: List<SearchResult>) {
        _physicalSearchResults.value = results
    }

    fun setObservedLastError() {
        viewModelScope.launch { syncStatusService.setObservedLastError() }
    }

    private fun hasZoomLevelChanged(currentZoomLevel: Float): Boolean = previousZoomLevel != currentZoomLevel

    private fun hasCameraCenterChanged(currentCenterPosition: GeoBounds): Boolean =
        locationProvider.distanceBetweenCenters(previousCameraGeoBounds, currentCenterPosition) != 0.0

    private fun transformBounds(bounds: GeoBounds?, mode: FilterMode): GeoBounds {
        return if (
            bounds != null &&
            isLocationEnabled.value == true &&
            (exploreTopic == ExploreTopic.ATMs || mode == FilterMode.Nearby)
        ) {
            val radiusBounds =
                locationProvider.getRadiusBounds(
                    bounds.centerLat,
                    bounds.centerLng,
                    radius
                )
            this.radiusBounds = radiusBounds
            radiusBounds
        } else {
            radiusBounds = null
            GeoBounds.noBounds
        }
    }

    fun trackFilterEvents(dashPaymentOn: Boolean, giftCardPaymentOn: Boolean) {
        if (exploreTopic == ExploreTopic.Merchants) {
            if (dashPaymentOn) {
                logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_SELECT_DASH)
            }

            if (giftCardPaymentOn) {
                logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_SELECT_GIFT_CARD)
            }
        }

        val currentSortOption = _appliedFilters.value.sortOption
        logEvent(
            if (exploreTopic == ExploreTopic.Merchants) {
                when (currentSortOption) {
                    SortOption.Name -> AnalyticsConstants.Explore.FILTER_MERCHANT_SORT_BY_NAME
                    SortOption.Distance -> AnalyticsConstants.Explore.FILTER_MERCHANT_SORT_BY_DISTANCE
                    SortOption.Discount -> AnalyticsConstants.Explore.FILTER_MERCHANT_SORT_BY_DISTANCE
                }
            } else {
                when (currentSortOption) {
                    SortOption.Name -> AnalyticsConstants.Explore.FILTER_ATM_SORT_BY_NAME
                    SortOption.Distance -> AnalyticsConstants.Explore.FILTER_ATM_SORT_BY_DISTANCE
                    SortOption.Discount -> ""
                }
            }
        )

        if (_appliedFilters.value.territory.isEmpty()) {
            if (exploreTopic == ExploreTopic.Merchants) {
                logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_CURRENT_LOCATION)
            } else {
                logEvent(AnalyticsConstants.Explore.FILTER_ATM_CURRENT_LOCATION)
            }
        } else {
            if (exploreTopic == ExploreTopic.Merchants) {
                logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_SELECTED_LOCATION)
            } else {
                logEvent(AnalyticsConstants.Explore.FILTER_ATM_SELECTED_LOCATION)
            }
        }

        logEvent(
            when (_appliedFilters.value.radius) {
                1 -> {
                    if (exploreTopic == ExploreTopic.Merchants) {
                        AnalyticsConstants.Explore.FILTER_MERCHANT_ONE_MILE
                    } else {
                        AnalyticsConstants.Explore.FILTER_ATM_ONE_MILE
                    }
                }
                5 -> {
                    if (exploreTopic == ExploreTopic.Merchants) {
                        AnalyticsConstants.Explore.FILTER_MERCHANT_FIVE_MILE
                    } else {
                        AnalyticsConstants.Explore.FILTER_ATM_FIVE_MILE
                    }
                }
                50 -> {
                    if (exploreTopic == ExploreTopic.Merchants) {
                        AnalyticsConstants.Explore.FILTER_MERCHANT_FIFTY_MILE
                    } else {
                        AnalyticsConstants.Explore.FILTER_ATM_FIFTY_MILE
                    }
                }
                else -> {
                    if (exploreTopic == ExploreTopic.Merchants) {
                        AnalyticsConstants.Explore.FILTER_MERCHANT_TWENTY_MILE
                    } else {
                        AnalyticsConstants.Explore.FILTER_ATM_TWENTY_MILE
                    }
                }
            }
        )

        if (_isLocationEnabled.value == true) {
            if (exploreTopic == ExploreTopic.Merchants) {
                logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_LOCATION_ALLOWED)
            } else {
                logEvent(AnalyticsConstants.Explore.FILTER_ATM_LOCATION_ALLOWED)
            }
        } else {
            if (exploreTopic == ExploreTopic.Merchants) {
                logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_LOCATION_DENIED)
            } else {
                logEvent(AnalyticsConstants.Explore.FILTER_ATM_LOCATION_DENIED)
            }
        }

        if (exploreTopic == ExploreTopic.Merchants) {
            logEvent(AnalyticsConstants.Explore.FILTER_MERCHANT_APPLY_ACTION)
        } else {
            logEvent(AnalyticsConstants.Explore.FILTER_ATM_APPLY_ACTION)
        }
    }

    private fun logFilterChange(mode: FilterMode) {
        if (exploreTopic == ExploreTopic.Merchants) {
            when (mode) {
                FilterMode.Online ->
                    analyticsService.logEvent(AnalyticsConstants.Explore.ONLINE_MERCHANTS, mapOf())
                FilterMode.Nearby ->
                    analyticsService.logEvent(AnalyticsConstants.Explore.NEARBY_MERCHANTS, mapOf())
                else -> analyticsService.logEvent(AnalyticsConstants.Explore.ALL_MERCHANTS, mapOf())
            }
        } else {
            when (mode) {
                FilterMode.Buy -> analyticsService.logEvent(AnalyticsConstants.Explore.BUY_ATM, mapOf())
                FilterMode.Sell -> analyticsService.logEvent(AnalyticsConstants.Explore.SELL_ATM, mapOf())
                FilterMode.BuySell -> analyticsService.logEvent(AnalyticsConstants.Explore.BUY_SELL_ATM, mapOf())
                else -> analyticsService.logEvent(AnalyticsConstants.Explore.ALL_ATM, mapOf())
            }
        }
    }

    fun logFiltersOpened(fromTop: Boolean) {
        if (fromTop) {
            if (exploreTopic == ExploreTopic.Merchants) {
                analyticsService.logEvent(AnalyticsConstants.Explore.FILTER_MERCHANTS_TOP, mapOf())
            } else {
                analyticsService.logEvent(AnalyticsConstants.Explore.FILTER_ATM_TOP, mapOf())
            }
        }
    }

    fun logEvent(event: String) {
        analyticsService.logEvent(event, mapOf())
    }
}
