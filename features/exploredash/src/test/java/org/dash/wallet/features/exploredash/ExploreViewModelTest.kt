/*
 * Copyright 2021 Dash Core Group.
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

package org.dash.wallet.features.exploredash

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.services.NetworkStateInt
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProviderType
import org.dash.wallet.features.exploredash.data.explore.ExploreDataSource
import org.dash.wallet.features.exploredash.data.explore.model.GeoBounds
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.data.explore.model.MerchantType
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.dash.wallet.features.exploredash.data.explore.model.SortOption
import org.dash.wallet.features.exploredash.repository.DataSyncStatusService
import org.dash.wallet.features.exploredash.services.UserLocation
import org.dash.wallet.features.exploredash.services.UserLocationStateInt
import org.dash.wallet.features.exploredash.ui.explore.DenomOption
import org.dash.wallet.features.exploredash.ui.explore.ExploreTopic
import org.dash.wallet.features.exploredash.ui.explore.ExploreViewModel
import org.dash.wallet.features.exploredash.ui.explore.FilterMode
import org.dash.wallet.features.exploredash.ui.explore.ScreenState
import org.dash.wallet.features.exploredash.utils.ExploreConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.mockito.Mockito
import org.mockito.kotlin.*
import org.mockito.stubbing.Answer

/**
 * A pager asks its factory for a new [PagingSource] on every refresh and fails when it gets the one it had
 * (a mock's null both times). That failure is thrown on the test Main dispatcher after the test has ended, and
 * the next test to use runTest reports it. So every unstubbed paging call gets a new, empty source.
 * The result counts are suspend functions, for which the default answer is null, not 0: the view model
 * unboxes it on its worker scope and the NPE surfaces in a later test the same way, so they answer 0.
 */
private val freshPagingSources = Answer<Any?> { invocation ->
    if (PagingSource::class.java.isAssignableFrom(invocation.method.returnType)) {
        EmptyPagingSource<Any>()
    } else if (invocation.method.name.let { it.endsWith("ResultCount") || it.endsWith("ResultsCount") }) {
        0
    } else {
        Mockito.RETURNS_DEFAULTS.answer(invocation)
    }
}

private fun mockDataSource(stubbing: KStubbing<ExploreDataSource>.(ExploreDataSource) -> Unit = {}): ExploreDataSource =
    Mockito.mock(ExploreDataSource::class.java, freshPagingSources).also { KStubbing(it).stubbing(it) }

private class EmptyPagingSource<T : Any> : PagingSource<Int, T>() {
    override fun getRefreshKey(state: PagingState<Int, T>): Int? = null
    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> =
        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
}

@ExperimentalCoroutinesApi
class MainCoroutineRule(
    private val testDispatcher: TestDispatcher = UnconfinedTestDispatcher()
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(testDispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

@FlowPreview
@ExperimentalCoroutinesApi
class ExploreViewModelTest {
    private val merchants =
        listOf(
            Merchant(
                plusCode = "",
                addDate = "2021-09-08 11:22",
                updateDate = "2021-09-08 12:22",
                deeplink = "",
                paymentMethod = "gift card"
            ).apply {
                id = 1
                name = "Google Play"
                active = true
                address1 = "Address1 1"
                address2 = "Address2 1"
                address3 = "Address3 1"
                address4 = "Address4 1 Birmingham"
                latitude = 35.223312
                longitude = -119.130063
                territory = "Alabama"
                website = ""
                phone = ""
                type = "online"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "2021-09-09 11:23",
                updateDate = "2021-09-09 12:23",
                deeplink = "",
                paymentMethod = "dash"
            ).apply {
                id = 2
                name = "Amazon"
                active = true
                address1 = "Address1 2"
                address2 = "Address2 2"
                address3 = "Address3 2"
                address4 = "Address4 2 New Orleans"
                latitude = 35.223312
                longitude = -119.130063
                territory = "Louisiana"
                website = ""
                phone = ""
                type = "both"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "2021-09-10 11:24",
                updateDate = "2021-09-10 12:24",
                deeplink = "",
                paymentMethod = "dash"
            ).apply {
                id = 3
                name = "Bark Box"
                active = true
                address1 = "Address1 3"
                address2 = "Address2 3"
                address3 = "Address3 3"
                address4 = "Address4 3 Houston"
                latitude = 35.223312
                longitude = -119.130063
                territory = "Texas"
                website = ""
                phone = ""
                type = "physical"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "2021-09-11 11:25",
                updateDate = "2021-09-11 12:25",
                deeplink = "",
                paymentMethod = "gift card"
            ).apply {
                id = 4
                name = "Dunkin Donuts"
                active = true
                address1 = "Address1 4"
                address2 = "Address2 4"
                address3 = "Address3 4"
                address4 = "Address4 4 Austin"
                latitude = 35.223312
                longitude = -119.130063
                territory = "Texas"
                website = ""
                phone = ""
                type = "physical"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "2021-09-11 11:25",
                updateDate = "2021-09-11 12:25",
                deeplink = "",
                paymentMethod = "dash"
            ).apply {
                id = 5
                name = "Merchant 1"
                active = true
                address1 = "Address1 5"
                address2 = "Address2 5"
                address3 = "Address3 5"
                address4 = "Address4 5"
                latitude = 35.223312
                longitude = -119.130063
                territory = ""
                website = ""
                phone = ""
                type = "online"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "2021-09-11 11:25",
                updateDate = "2021-09-11 12:25",
                deeplink = "",
                paymentMethod = "gift card"
            ).apply {
                id = 6
                name = "Merchant 2"
                active = true
                address1 = "Address1 6"
                address2 = "Address2 6"
                address3 = "Address3 6"
                address4 = "Address4 6"
                latitude = 35.223312
                longitude = -119.130063
                territory = ""
                website = ""
                phone = ""
                type = "both"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "2021-09-11 11:25",
                updateDate = "2021-09-11 12:25",
                deeplink = "",
                paymentMethod = "dash"
            ).apply {
                id = 7
                name = "Merchant 3"
                active = true
                address1 = "Address1 7"
                address2 = "Address2 7"
                address3 = "Address3 7"
                address4 = "Address4 7"
                latitude = 35.223312
                longitude = -119.130063
                territory = "Louisiana"
                website = ""
                phone = ""
                type = "physical"
                logoLocation = ""
            },
            Merchant(
                plusCode = "",
                addDate = "",
                updateDate = "",
                deeplink = "https://dashspend.page.link/AMC",
                paymentMethod = "gift card"
            ).apply {
                id = 19630
                name = "AMC Theatres"
                active = true
                address1 = "3760 Princeton Lakes Pkwy."
                latitude = 33.658332
                longitude = -84.5100182
                website = "http://www.amctheatres.com"
                territory = "Georgia"
                city = "Atlanta"
                type = "both"
                logoLocation = "https://api.giftango.com/imageservice/Images/042507_logo_600x380.png"
            },
            Merchant(
                plusCode = "",
                addDate = "",
                updateDate = "",
                deeplink = "https://dashspend.page.link/Applebees",
                paymentMethod = "gift card"
            ).apply {
                id = 20826
                name = "Applebee's"
                active = true
                address1 = "New Spring Road S.E."
                latitude = 33.8846705
                longitude = -84.4731042
                website = "http://www.applebees.com"
                territory = "Georgia"
                city = "Atlanta"
                type = "both"
                logoLocation = "https://api.giftango.com/imageservice/Images/0117472_logo_600x380.png"
            }
        )

    @get:Rule var rule: TestRule = InstantTaskExecutorRule()
    @get:Rule var mainCoroutineRule = MainCoroutineRule()

    private val viewModels = mutableListOf<ExploreViewModel>()

    private fun track(viewModel: ExploreViewModel) {
        viewModels.add(viewModel)
    }

    /**
     * Runs before the rule resets Main. Both scopes keep collecting after a test: [ExploreViewModel.location]
     * on viewModelScope, with producers on Dispatchers.IO, and the search flows on the worker scope, which
     * subscribe to paging flows shared in viewModelScope. Work of either that resumes on Main after the reset
     * fails a later test. The worker scope is not a child of viewModelScope and onCleared() does not cancel
     * it on this branch (master's #1879 does), so its job is read by reflection; once #1879 is merged in,
     * clearing a ViewModelStore that holds the view model does both.
     */
    @After
    fun cancelViewModelWork() {
        cancelAndAwait(viewModels.map { workerJobOf(it) })
        cancelAndAwait(viewModels.map { it.viewModelScope.coroutineContext.job })
    }

    private fun workerJobOf(viewModel: ExploreViewModel): Job =
        ExploreViewModel::class.java.getDeclaredField("workerJob").apply { isAccessible = true }.get(viewModel) as Job

    private val networkState = mock<NetworkStateInt> {
        on { isConnected } doReturn MutableStateFlow(true)
        on { observeCountryFromIP() } doReturn flowOf("US")
    }

    private val mockPreferences = mock<ExploreConfig>().stub {
        onBlocking { get<Long>(any()) }.doReturn(-1L)
    }

    @Test
    fun filterByTerritoryIsCorrect() {
        runBlocking {
            val territory = "Texas"
            val dataSource =
                mockDataSource {
                    on { observePhysicalMerchants(eq(""), eq(territory), eq(""), any(), any(), any(), any()) } doReturn
                        flow { emit(merchants.filter { it.territory == territory }) }
                }

            val locationState =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(0.0), eq(0.0), any()) } doReturn GeoBounds.noBounds
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }

            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }
            val analyticsService = mock<AnalyticsService>()

            val viewModel = ExploreViewModel(
                dataSource,
                locationState,
                dataSyncStatus,
                networkState,
                mockPreferences,
                analyticsService
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.All) // Set filter mode before other operations
            viewModel.setFilters("", territory, 5, SortOption.Name, DenomOption.Both)
            viewModel.searchBounds = GeoBounds.noBounds

            // Allow flows to emit by waiting briefly
            kotlinx.coroutines.delay(100)

            // Should return active Texas merchants
            val expected =
                merchants.filter { it.territory == territory && it.active != false && it.type != MerchantType.ONLINE }
            val actual = viewModel.boundedSearchFlow.first()

            assertEquals(expected, actual)
            verify(dataSource).observePhysicalMerchants("", territory, "", DenomOption.Both, "", GeoBounds.noBounds)
            verify(locationState).getRadiusBounds(0.0, 0.0, viewModel.radius)
        }
    }

    @Test
    fun filterByQueryAndDashPaymentTypeIsCorrect() {
        runBlocking {
            val query = "merch"
            val bounds = GeoBounds.noBounds.apply { zoomLevel = ExploreViewModel.MIN_ZOOM_LEVEL + 1 }

            val dataSource =
                mockDataSource {
                    on {
                        observePhysicalMerchants(eq(query), eq(""), eq(PaymentMethod.DASH), any(), any(), any(), any())
                    } doReturn
                        flow {
                            emit(
                                merchants
                                    .filter { it.name?.lowercase()?.startsWith(query) ?: false }
                                    .filter { it.type != MerchantType.ONLINE }
                                    .filter { it.paymentMethod == PaymentMethod.DASH }
                            )
                        }
                }

            val locationState =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(0.0), eq(0.0), any()) } doReturn GeoBounds.noBounds
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }

            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }
            val analyticsService = mock<AnalyticsService>()

            val viewModel = ExploreViewModel(
                dataSource,
                locationState,
                dataSyncStatus,
                networkState,
                mockPreferences,
                analyticsService
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.Nearby)
            viewModel.searchBounds = bounds
            viewModel.setFilters(PaymentMethod.DASH, "", 20, SortOption.Name, DenomOption.Both)
            viewModel.submitSearchQuery(query)

            // Allow flows to emit by waiting briefly
            kotlinx.coroutines.delay(100)

            // Should return active physical merchants matching query and Dash payment method
            val expected =
                merchants
                    .filter { it.name?.lowercase()?.startsWith(query) ?: false }
                    .filter { (it.type == MerchantType.PHYSICAL || it.type == MerchantType.BOTH) }
                    .filter { it.active != false }
                    .filter { it.paymentMethod == PaymentMethod.DASH }
            val actual = viewModel.boundedSearchFlow.first()

            assertEquals(expected, actual)
            verify(dataSource).observePhysicalMerchants(query, "", PaymentMethod.DASH, DenomOption.Both, "", bounds)
            verify(locationState).getRadiusBounds(0.0, 0.0, viewModel.radius)
        }
    }

    @Test
    fun filterByQueryAndTerritoryIsCorrect() {
        runBlocking {
            val query = "mer"
            val territory = "Louisiana"

            val dataSource =
                mockDataSource {
                    on {
                        observePhysicalMerchants(eq(query), eq(territory), eq(""), any(), any(), any(), any())
                    } doReturn flow {
                        emit(
                            merchants.filter {
                                (it.name?.lowercase()?.startsWith(query) ?: false) && it.territory == territory
                            }
                        )
                    }
                }

            val locationState =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(0.0), eq(0.0), any()) } doReturn GeoBounds.noBounds
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }

            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }
            val analyticsService = mock<AnalyticsService>()

            val viewModel = ExploreViewModel(
                dataSource,
                locationState,
                dataSyncStatus,
                networkState,
                mockPreferences,
                analyticsService
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.All)
            viewModel.setFilters("", territory, 5, SortOption.Name, DenomOption.Both)
            viewModel.searchBounds = GeoBounds.noBounds
            viewModel.submitSearchQuery(query)

            // Allow flows to emit by waiting briefly
            kotlinx.coroutines.delay(100)

            // Should return active merchants matching query and territory
            val expected =
                merchants.filter {
                    it.name?.lowercase()?.startsWith(query) ?: false && it.territory == territory && it.active != false
                }
            val actual = viewModel.boundedSearchFlow.first()

            assertEquals(expected, actual)
            verify(dataSource).observePhysicalMerchants(query, territory, "", DenomOption.Both, "", GeoBounds.noBounds)
            verify(locationState).getRadiusBounds(0.0, 0.0, viewModel.radius)
        }
    }

    @Test
    fun filterByGeoBoundsIsCorrect() {
        runBlocking {
            val userLat = 33.712711
            val userLng = -84.4951037
            val bounds =
                GeoBounds(
                    northLat = 34.002174157200685,
                    eastLng = -84.14712188964452,
                    southLat = 33.423247842799306,
                    westLng = -84.8430855103555,
                    centerLat = userLat,
                    centerLng = userLng,
                    zoomLevel = ExploreViewModel.MIN_ZOOM_LEVEL + 1
                )

            val dataSource =
                mockDataSource {
                    on { observePhysicalMerchants(eq(""), eq(""), eq(""), any(), any(), any(), any()) } doReturn
                        flow {
                            emit(
                                merchants
                                    .filter { it.type != MerchantType.ONLINE }
                                    .filter {
                                        (it.latitude ?: 0.0) < bounds.northLat &&
                                            (it.latitude ?: 0.0) > bounds.southLat &&
                                            (it.longitude ?: 0.0) < bounds.eastLng &&
                                            (it.longitude ?: 0.0) > bounds.westLng
                                    }
                            )
                        }
                }

            val locationMock =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(userLat), eq(userLng), any()) } doReturn bounds
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }
            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }
            val analyticsService = mock<AnalyticsService>()

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                analyticsService
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.Nearby)
            viewModel.searchBounds =
                GeoBounds(90.0, 180.0, -90.0, -180.0, userLat, userLng).apply {
                    zoomLevel = ExploreViewModel.MIN_ZOOM_LEVEL + 1
                }

            // Allow flows to emit by waiting briefly
            kotlinx.coroutines.delay(100)

            val expected =
                merchants
                    .filter { (it.type == MerchantType.PHYSICAL || it.type == MerchantType.BOTH) }
                    .filter { it.active != false }
                    .filter {
                        (it.latitude ?: 0.0) < bounds.northLat &&
                            (it.latitude ?: 0.0) > bounds.southLat &&
                            (it.longitude ?: 0.0) < bounds.eastLng &&
                            (it.longitude ?: 0.0) > bounds.westLng
                    }
            val actual = viewModel.boundedSearchFlow.first()

            assertEquals(expected, actual)
            verify(dataSource).observePhysicalMerchants("", "", "", DenomOption.Both, "", bounds)
            verify(locationMock).getRadiusBounds(userLat, userLng, viewModel.radius)
        }
    }

    @Test
    fun openAllMerchantLocations_withoutMapBounds_stillLoadsLocations() {
        // Regression test: the Google Map camera callback is the only writer of searchBounds.
        // Without Google Play Services it never fires, and the locations flow used to wait on
        // it forever, leaving the merchant locations screen permanently blank.
        runBlocking {
            val physicalLocations = merchants.filter { it.type == MerchantType.PHYSICAL }
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(physicalLocations) }
                }

            val locationMock = mock<UserLocationStateInt> {
                onBlocking { getCountryCodeFromLocation() } doReturn "US"
            }
            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            // searchBounds is deliberately never set — location services unavailable

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            kotlinx.coroutines.delay(200)

            assertEquals(physicalLocations, viewModel.allMerchantLocations.value)
            verify(dataSource).observeMerchantLocations(
                eq("merchant1"),
                eq("DashSpend"),
                eq(""),
                eq(""),
                eq(DenomOption.Both),
                eq(""),
                eq(GeoBounds.noBounds),
                eq(100)
            )
            verify(locationMock, never()).getRadiusBounds(any(), any(), any())
        }
    }

    /** The value is set by a worker on a real thread, so it is waited for, not expected after a fixed time. */
    private suspend fun <T> LiveData<T>.awaitValue(done: (T?) -> Boolean): T? = withTimeout(10_000) {
        while (!done(value)) {
            kotlinx.coroutines.delay(10)
        }
        value
    }

    @Test
    fun aStoreWithoutCoordinates_hasNoDistance_andComesLast() = runBlocking {
        val unknown = Merchant().apply {
            merchantId = "merchant1"
            type = MerchantType.PHYSICAL
            latitude = null
            longitude = null
        }
        val known = Merchant().apply {
            merchantId = "merchant1"
            type = MerchantType.PHYSICAL
            latitude = 30.1
            longitude = -97.0
        }
        val dataSource = mockDataSource {
            onBlocking {
                observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
            } doReturn flowOf(listOf(unknown, known))
        }
        val locationMock = mock<UserLocationStateInt> {
            on { observeUpdates() } doReturn flowOf(UserLocation(30.0, -97.0, 10.0))
            on { distanceBetween(any(), any(), any(), any()) } doReturn 11_000.0
            onBlocking { getCountryCodeFromLocation() } doReturn "US"
        }
        val dataSyncStatus = mock<DataSyncStatusService> {
            on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
            on { hasObservedLastError() } doReturn flow { emit(false) }
        }
        val viewModel = ExploreViewModel(
            dataSource,
            locationMock,
            dataSyncStatus,
            networkState,
            mockPreferences,
            mock<AnalyticsService>()
        ).also(::track)
        viewModel.init(ExploreTopic.Merchants)
        // the screen observes it: without an observer it has no value
        val observer = Observer<UserLocation?> { }
        viewModel.currentUserLocation.observeForever(observer)
        viewModel.setFilterMode(FilterMode.All)
        viewModel.monitorUserLocation()
        viewModel.currentUserLocation.awaitValue { it != null }

        viewModel.openAllMerchantLocations("merchant1", "DashSpend")

        val locations = viewModel.allMerchantLocations.awaitValue { !it.isNullOrEmpty() }.orEmpty()
        viewModel.currentUserLocation.removeObserver(observer)
        assertEquals(listOf(30.1, null), locations.map { it.latitude })
        assertEquals(listOf(11_000.0, Double.NaN), locations.map { it.distance })
    }

    @Test
    fun openAllMerchantLocations_nearbyWithoutMapBounds_usesUserLocationNotOrigin() {
        // Regression test for the review finding on the noBounds fallback: in Nearby mode
        // with location enabled but no map bounds, the radius must be centered on the
        // user's location — never on the noBounds placeholder center (0, 0).
        runBlocking {
            val userLat = 33.712711
            val userLng = -84.4951037
            val userBounds = GeoBounds(
                northLat = 34.002174157200685,
                eastLng = -84.14712188964452,
                southLat = 33.423247842799306,
                westLng = -84.8430855103555,
                centerLat = userLat,
                centerLng = userLng
            )
            val physicalLocations = merchants.filter { it.type == MerchantType.PHYSICAL }
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(physicalLocations) }
                }

            val locationMock =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(userLat), eq(userLng), any()) } doReturn userBounds
                    on { observeUpdates() } doReturn flowOf(UserLocation(userLat, userLng, 10.0))
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }
            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.Nearby)
            viewModel.monitorUserLocation()
            kotlinx.coroutines.delay(100)
            // searchBounds is deliberately never set — the map never initialized

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            kotlinx.coroutines.delay(200)

            assertEquals(physicalLocations, viewModel.allMerchantLocations.value)
            verify(locationMock).getRadiusBounds(userLat, userLng, viewModel.radius)
            verify(locationMock, never()).getRadiusBounds(eq(0.0), eq(0.0), any())
            verify(dataSource).observeMerchantLocations(
                eq("merchant1"),
                eq("DashSpend"),
                eq(""),
                eq(""),
                eq(DenomOption.Both),
                eq(""),
                eq(userBounds),
                any()
            )
        }
    }

    private fun multiLocationChain(): Merchant =
        Merchant(
            plusCode = "",
            addDate = "2021-09-08 11:22",
            updateDate = "2021-09-08 12:22",
            deeplink = "",
            paymentMethod = "gift card"
        ).apply {
            id = 100
            merchantId = "merchant1"
            source = "DashSpend"
            name = "Chipotle"
            active = true
            type = MerchantType.ONLINE
            // The grouped Online query counts the chain's online and "both" rows
            physicalAmount = 25
        }

    private fun viewModelWithLocationDisabled(dataSource: ExploreDataSource): ExploreViewModel {
        dataSource.stub { onBlocking { getGiftCardProvidersFor(any()) } doReturn emptyList() }
        val locationMock = mock<UserLocationStateInt> {
            onBlocking { getCountryCodeFromLocation() } doReturn "US"
        }
        val dataSyncStatus = mock<DataSyncStatusService> {
            on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
            on { hasObservedLastError() } doReturn flow { emit(false) }
        }
        return ExploreViewModel(
            dataSource,
            locationMock,
            dataSyncStatus,
            networkState,
            mockPreferences,
            mock<AnalyticsService>()
        ).also(::track).also { it.init(ExploreTopic.Merchants) }
    }

    private fun addressLessLocation(locationId: Int): Merchant =
        Merchant(
            plusCode = "merged",
            addDate = "2021-09-08 11:22",
            updateDate = "2021-09-08 12:22",
            deeplink = "",
            paymentMethod = "gift card"
        ).apply {
            id = locationId
            merchantId = "merchant1"
            source = "CTX"
            name = "Starbucks"
            active = true
            type = MerchantType.PHYSICAL
            // Coordinates survive, everything a person could read does not
            address1 = ""
            city = ""
            territory = ""
            latitude = 33.21492
            longitude = -86.82601
        }

    @Test
    fun openAllMerchantLocations_locationsWithoutAddresses_opensDetailsInsteadOfPicker() {
        // Regression test: explore records can carry coordinates but no street, city or
        // territory. A picker listing them shows nothing but blank rows, so the merchant
        // details screen is opened instead.
        runBlocking {
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(listOf(addressLessLocation(1), addressLessLocation(2))) }
                }
            val viewModel = viewModelWithLocationDisabled(dataSource)

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            kotlinx.coroutines.delay(200)

            assertEquals(ScreenState.DetailsGrouped, viewModel.screenState.value)
        }
    }

    @Test
    fun openAllMerchantLocations_someLocationsHaveAddresses_opensThePicker() {
        // The picker is still the right destination as soon as one location can be told apart.
        runBlocking {
            val readable = addressLessLocation(1).apply {
                address1 = "2171 Kent Dairy Rd"
                city = "Alabaster"
                territory = "Alabama"
            }
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(listOf(addressLessLocation(2), readable)) }
                }
            val viewModel = viewModelWithLocationDisabled(dataSource)

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            kotlinx.coroutines.delay(200)

            assertEquals(ScreenState.MerchantLocations, viewModel.screenState.value)
        }
    }

    @Test
    fun openMerchantDetails_onlineTabGroupedChain_opensDetailsNotAllLocations() {
        // Regression test: in the Online tab, tapping a chain whose grouped row counts many
        // physical locations, with location services disabled, must open the merchant details.
        // It used to fall through to the all-locations screen (which the seeded noBounds query
        // then filled with every location of the chain).
        runBlocking {
            val dataSource = mockDataSource()
            val viewModel = viewModelWithLocationDisabled(dataSource)
            viewModel.setFilterMode(FilterMode.Online)
            val chain = multiLocationChain()

            viewModel.openMerchantDetails(chain, isGrouped = true)
            kotlinx.coroutines.delay(100)

            assertEquals(ScreenState.DetailsGrouped, viewModel.screenState.value)
            assertEquals(chain, viewModel.selectedItem.value)
            verify(dataSource, never()).observeMerchantLocations(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun openMerchantDetails_allTabGroupedChainWithoutLocation_opensAllLocations() {
        // Counterpart of the Online-tab test: on the physical tabs the all-locations screen is
        // still the right destination when the nearest location cannot be resolved.
        runBlocking {
            val physicalLocations = merchants.filter { it.type == MerchantType.PHYSICAL }
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(physicalLocations) }
                }
            val viewModel = viewModelWithLocationDisabled(dataSource)
            viewModel.setFilterMode(FilterMode.All)
            val chain = multiLocationChain()

            viewModel.openMerchantDetails(chain, isGrouped = true)
            kotlinx.coroutines.delay(200)

            assertEquals(ScreenState.MerchantLocations, viewModel.screenState.value)
            assertEquals(physicalLocations, viewModel.allMerchantLocations.value)
        }
    }

    @Test
    fun openAllMerchantLocations_nearbyLocationArrivesLate_narrowsToTheUserRadius() {
        // Regression test: monitorUserLocation() marks location as enabled before the first fix
        // lands. Opening the screen in that window queried unbounded, and nothing restarted the
        // query when the fix arrived, so Nearby kept showing locations from everywhere.
        runBlocking {
            val userLat = 33.712711
            val userLng = -84.4951037
            val userBounds = GeoBounds(
                northLat = 34.002174157200685,
                eastLng = -84.14712188964452,
                southLat = 33.423247842799306,
                westLng = -84.8430855103555,
                centerLat = userLat,
                centerLng = userLng
            )
            val physicalLocations = merchants.filter { it.type == MerchantType.PHYSICAL }
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(physicalLocations) }
                }

            val locationUpdates = MutableSharedFlow<UserLocation>(replay = 0, extraBufferCapacity = 1)
            val locationMock =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(userLat), eq(userLng), any()) } doReturn userBounds
                    on { observeUpdates() } doReturn locationUpdates
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }
            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.Nearby)
            viewModel.monitorUserLocation()
            // no fix yet, and no map bounds either — the map never initialized

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            kotlinx.coroutines.delay(200)

            // Nothing to centre on yet, so the screen fills rather than staying empty
            verify(dataSource).observeMerchantLocations(
                eq("merchant1"),
                eq("DashSpend"),
                eq(""),
                eq(""),
                eq(DenomOption.Both),
                eq(""),
                eq(GeoBounds.noBounds),
                any()
            )

            locationUpdates.emit(UserLocation(userLat, userLng, 10.0))
            kotlinx.coroutines.delay(200)

            // The fix landed: the query is redone around the user
            verify(dataSource).observeMerchantLocations(
                eq("merchant1"),
                eq("DashSpend"),
                eq(""),
                eq(""),
                eq(DenomOption.Both),
                eq(""),
                eq(userBounds),
                any()
            )
            verify(locationMock, never()).getRadiusBounds(eq(0.0), eq(0.0), any())
        }
    }

    @Test
    fun openAllMerchantLocations_locationGrantedWhileOpen_narrowsToTheUserRadius() {
        // Regression test: onResume calls monitorUserLocation() when permission has just been
        // granted, which writes _isLocationEnabled but never _searchBounds. Keying the radius on
        // the bounds alone left an already-open Nearby screen querying unbounded for good.
        runBlocking {
            val userLat = 33.712711
            val userLng = -84.4951037
            val userBounds = GeoBounds(
                northLat = 34.002174157200685,
                eastLng = -84.14712188964452,
                southLat = 33.423247842799306,
                westLng = -84.8430855103555,
                centerLat = userLat,
                centerLng = userLng
            )
            val physicalLocations = merchants.filter { it.type == MerchantType.PHYSICAL }
            val dataSource =
                mockDataSource {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow { emit(physicalLocations) }
                }
            val locationMock =
                mock<UserLocationStateInt> {
                    on { getRadiusBounds(eq(userLat), eq(userLng), any()) } doReturn userBounds
                    on { observeUpdates() } doReturn flowOf(UserLocation(userLat, userLng, 10.0))
                    onBlocking { getCountryCodeFromLocation() } doReturn "US"
                }
            val dataSyncStatus =
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            ).also(::track)
            viewModel.init(ExploreTopic.Merchants)
            viewModel.setFilterMode(FilterMode.Nearby)
            // location is still denied, and the map never produced bounds

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            kotlinx.coroutines.delay(200)

            verify(dataSource).observeMerchantLocations(
                eq("merchant1"),
                eq("DashSpend"),
                eq(""),
                eq(""),
                eq(DenomOption.Both),
                eq(""),
                eq(GeoBounds.noBounds),
                any()
            )

            // Permission granted while the screen is open
            viewModel.monitorUserLocation()
            kotlinx.coroutines.delay(200)

            verify(dataSource).observeMerchantLocations(
                eq("merchant1"),
                eq("DashSpend"),
                eq(""),
                eq(""),
                eq(DenomOption.Both),
                eq(""),
                eq(userBounds),
                any()
            )
        }
    }

    @Test
    fun onMapMarkerSelected_CorrectSelectedItem() {
        runBlocking {
            val locationMock = mock<UserLocationStateInt> {
                onBlocking { getCountryCodeFromLocation() } doReturn "US"
            }
            val dataSource = mockDataSource()
            val dataSyncStatus = mock<DataSyncStatusService> {
                on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                on { hasObservedLastError() } doReturn flow { emit(false) }
            }
            val analyticsService = mock<AnalyticsService>()

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                analyticsService
            ).also(::track)
            viewModel.setPhysicalResults(merchants)
            viewModel.onMapMarkerSelected(5)

            val expected = merchants.first { it.id == 5 }
            val actual = viewModel.selectedItem.value as Merchant

            assertEquals(expected, actual)
        }
    }

    private fun viewModelIn(country: String, dataSource: ExploreDataSource): ExploreViewModel {
        val network = mock<NetworkStateInt> {
            on { isConnected } doReturn MutableStateFlow(true)
            on { observeCountryFromIP() } doReturn flowOf(country)
        }
        val dataSyncStatus = mock<DataSyncStatusService> {
            on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
            on { hasObservedLastError() } doReturn flow { emit(false) }
        }
        return ExploreViewModel(
            dataSource,
            mock<UserLocationStateInt>(),
            dataSyncStatus,
            network,
            mockPreferences,
            mock<AnalyticsService>()
        ).also(::track)
    }

    private fun verifyExcludedInTheList(country: String, excludeProvider: String) {
        runBlocking {
            val dataSource = mockDataSource()
            val viewModel = viewModelIn(country, dataSource)
            withTimeout(5000) { viewModel.location.first { it == country } }
            viewModel.init(ExploreTopic.Merchants)

            verify(dataSource, timeout(5000).atLeastOnce()).observeMerchantsPaging(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(excludeProvider)
            )
            viewModel.onExitSearch()
        }
    }

    @Test
    fun merchantList_whereDetailsHidePiggyCards_leavesItOutOfTheDiscount() {
        verifyExcludedInTheList("RU", "PiggyCards")
    }

    @Test
    fun merchantList_elsewhere_countsEveryProvider() {
        verifyExcludedInTheList("US", "")
    }

    @Test
    fun updateSelectedItem_publishesChangedTermsOfAnyProvider() {
        // PiggyCards has the best discount, so a change of CTX's terms leaves the merchant's own unchanged.
        val ctx = GiftCardProvider(1, "m", "CTX", "barcode", 380, true, "min-max", "ctx-m")
        val piggy = GiftCardProvider(2, "m", "PiggyCards", "barcode", 450, true, "fixed", "piggy-m")
        val opened = Merchant(merchantId = "m", savingsPercentage = 450, giftCardProviders = listOf(ctx, piggy))
        val viewModel = viewModelIn("US", mockDataSource())

        listOf(ctx.copy(savingsPercentage = 100), ctx.copy(denominationsType = "fixed")).forEach { refreshed ->
            viewModel.updateSelectedItem(opened)
            viewModel.updateSelectedItem(opened.deepCopy(giftCardProviders = listOf(refreshed, piggy)))

            assertEquals(listOf(refreshed, piggy), (viewModel.selectedItem.value as Merchant).giftCardProviders)
        }
    }

    private val ctxOffer = GiftCardProvider(1, "m", "CTX", "barcode", 380, true, "min-max", "ctx-m")
    private val cardsRelayOffer = GiftCardProvider(2, "m", "CardsRelay", "barcode", 260, true, "fixed", "cr-m")

    private fun detailsViewModel() = viewModelIn(
        "US",
        mockDataSource {
            onBlocking { getGiftCardProvidersFor(any()) } doReturn listOf(ctxOffer, cardsRelayOffer)
        }
    )

    @Test
    fun providerChoice_isKeptForTheOpenMerchant_andResetForAnother() = runBlocking {
        val viewModel = detailsViewModel()
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))
        assertEquals(GiftCardProviderType.CTX, viewModel.selectedProvider.value)

        viewModel.selectProvider(GiftCardProviderType.CardsRelay)
        // the refresh that runs again when the view is recreated, then another location of the merchant
        val opened = viewModel.selectedItem.value as Merchant
        viewModel.updateSelectedItem(
            opened.deepCopy(giftCardProviders = listOf(ctxOffer.copy(savingsPercentage = 1), cardsRelayOffer))
        )
        assertEquals(GiftCardProviderType.CardsRelay, viewModel.selectedProvider.value)
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))
        assertEquals(GiftCardProviderType.CardsRelay, viewModel.selectedProvider.value)

        viewModel.openMerchantDetails(Merchant(merchantId = "other"))
        assertEquals(GiftCardProviderType.CTX, viewModel.selectedProvider.value)
    }

    @Test
    fun providerChoice_isResetWhenTheMerchantIsOpenedAgainFromTheList() = runBlocking {
        val viewModel = detailsViewModel()
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))
        viewModel.selectProvider(GiftCardProviderType.CardsRelay)

        viewModel.openSearchResults()
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))

        assertEquals(GiftCardProviderType.CTX, viewModel.selectedProvider.value)
    }

    @Test
    fun pendingBuy_isNoLongerSelected_whenARefreshReplacesItsProvider() = runBlocking {
        val viewModel = detailsViewModel()
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))
        assertEquals(true, viewModel.isSelected("m", GiftCardProviderType.CTX))

        val opened = viewModel.selectedItem.value as Merchant
        viewModel.updateSelectedItem(
            opened.deepCopy(giftCardProviders = listOf(ctxOffer.copy(active = false), cardsRelayOffer))
        )

        assertEquals(GiftCardProviderType.CardsRelay, viewModel.selectedProvider.value)
        assertEquals(false, viewModel.isSelected("m", GiftCardProviderType.CTX))
        assertEquals(true, viewModel.isSelected("m", GiftCardProviderType.CardsRelay))

        viewModel.openSearchResults()
        assertEquals(false, viewModel.isSelected("m", GiftCardProviderType.CardsRelay))
    }

    @Test
    fun pendingBuy_isNoLongerSelected_whenARefreshLeavesNoActiveProvider() = runBlocking {
        val viewModel = viewModelIn(
            "US",
            mockDataSource { onBlocking { getGiftCardProvidersFor(any()) } doReturn listOf(cardsRelayOffer) }
        )
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))
        assertEquals(true, viewModel.isSelected("m", GiftCardProviderType.CardsRelay))

        // the only offer goes inactive: the selection stays on it, but it cannot be bought from
        val opened = viewModel.selectedItem.value as Merchant
        viewModel.updateSelectedItem(opened.deepCopy(giftCardProviders = listOf(cardsRelayOffer.copy(active = false))))

        assertEquals(GiftCardProviderType.CardsRelay, viewModel.selectedProvider.value)
        assertEquals(false, viewModel.isSelected("m", GiftCardProviderType.CardsRelay))
    }

    @Test
    fun pendingBuy_isNoLongerSelected_onceTheUserLeftTheDetails() = runBlocking {
        val viewModel = detailsViewModel()
        viewModel.openMerchantDetails(Merchant(merchantId = "m"))
        assertEquals(true, viewModel.isSelected("m", GiftCardProviderType.CTX))

        // back to the merchant's locations: the merchant and the provider stay selected
        viewModel.backFromMerchantLocation()

        assertEquals(ScreenState.MerchantLocations, viewModel.screenState.value)
        assertEquals(false, viewModel.isSelected("m", GiftCardProviderType.CTX))
    }

    @Test
    fun onCleared_cancelsTheWorkerScopeCollectors() {
        // viewModelWorkerScope is not a child of viewModelScope: unless onCleared() cancels it,
        // its collectors keep running on IO after the Explore screen (or a test) is done.
        runBlocking {
            val collecting = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val dataSource =
                mock<ExploreDataSource> {
                    onBlocking {
                        observeMerchantLocations(any(), any(), any(), any(), any(), any(), any(), any())
                    } doReturn flow {
                        collecting.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            // No init(): its paging collector touches viewModelScope (Main) while it unwinds,
            // which would race MainCoroutineRule's resetMain(). One worker collector is enough.
            val viewModel = ExploreViewModel(
                dataSource,
                mock<UserLocationStateInt> { onBlocking { getCountryCodeFromLocation() } doReturn "US" },
                mock<DataSyncStatusService> {
                    on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                },
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            ).also(::track) // clearing the store cancels the work but doesn't wait for it to end
            val store = ViewModelStore()
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = viewModel as T
            }
            assertSame(viewModel, ViewModelProvider(store, factory)[ExploreViewModel::class.java])

            viewModel.openAllMerchantLocations("merchant1", "DashSpend")
            withTimeout(5_000) { collecting.await() }
            assertFalse(cancelled.isCompleted)

            store.clear()

            withTimeout(5_000) { cancelled.await() }
        }
    }
}
