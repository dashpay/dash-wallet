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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.services.NetworkStateInt
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.data.explore.ExploreDataSource
import org.dash.wallet.features.exploredash.data.explore.model.GeoBounds
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.data.explore.model.MerchantType
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.dash.wallet.features.exploredash.data.explore.model.SearchResult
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.mockito.kotlin.*
import java.util.Locale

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

    private val networkState = mock<NetworkStateInt> {
        on { isConnected } doReturn MutableStateFlow(true)
        on { observeCountryFromIP() } doReturn flowOf("US")
    }

    private val mockPreferences = mock<ExploreConfig>().stub {
        onBlocking { get<Long>(any()) }.doReturn(-1L)
        on { selectedCountry } doReturn flowOf(null)
    }

    @Test
    fun filterByTerritoryIsCorrect() {
        runBlocking {
            val territory = "Texas"
            val dataSource =
                mock<ExploreDataSource> {
                    on {
                        observePhysicalMerchants(eq(""), eq(territory), eq(""), any(), any(), any(), any(), any())
                    } doReturn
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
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
            )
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
            verify(dataSource)
                .observePhysicalMerchants("", territory, "", DenomOption.Both, "", GeoBounds.noBounds, "")
            verify(locationState).getRadiusBounds(0.0, 0.0, viewModel.radius)
        }
    }

    @Test
    fun filterByQueryAndDashPaymentTypeIsCorrect() {
        runBlocking {
            val query = "merch"
            val bounds = GeoBounds.noBounds.apply { zoomLevel = ExploreViewModel.MIN_ZOOM_LEVEL + 1 }

            val dataSource =
                mock<ExploreDataSource> {
                    on {
                        observePhysicalMerchants(
                            eq(query),
                            eq(""),
                            eq(PaymentMethod.DASH),
                            any(),
                            any(),
                            any(),
                            any(),
                            any()
                        )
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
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
            )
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
                mock<ExploreDataSource> {
                    on {
                        observePhysicalMerchants(eq(query), eq(territory), eq(""), any(), any(), any(), any(), any())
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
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
            )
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
            verify(dataSource)
                .observePhysicalMerchants(query, territory, "", DenomOption.Both, "", GeoBounds.noBounds, "")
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
                mock<ExploreDataSource> {
                    on { observePhysicalMerchants(eq(""), eq(""), eq(""), any(), any(), any(), any(), any()) } doReturn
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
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
            )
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
                mock<ExploreDataSource> {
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            )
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
                mock<ExploreDataSource> {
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            )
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
            on { getCatalogGeneration() } doReturn flowOf(0)
            on { hasObservedLastError() } doReturn flow { emit(false) }
        }
        return ExploreViewModel(
            dataSource,
            locationMock,
            dataSyncStatus,
            networkState,
            mockPreferences,
            mock<AnalyticsService>()
        ).also { it.init(ExploreTopic.Merchants) }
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
                mock<ExploreDataSource> {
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
                mock<ExploreDataSource> {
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
            val dataSource = mock<ExploreDataSource>()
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
                mock<ExploreDataSource> {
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
                mock<ExploreDataSource> {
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            )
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
                mock<ExploreDataSource> {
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
                    on { getCatalogGeneration() } doReturn flowOf(0)
                    on { hasObservedLastError() } doReturn flow { emit(false) }
                }

            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                dataSyncStatus,
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            )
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
            val dataSource = mock<ExploreDataSource>()
            val dataSyncStatus = mock<DataSyncStatusService> {
                on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
                on { getCatalogGeneration() } doReturn flowOf(0)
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
            )
            viewModel.setPhysicalResults(merchants)
            viewModel.onMapMarkerSelected(5)

            val expected = merchants.first { it.id == 5 }
            val actual = viewModel.selectedItem.value as Merchant

            assertEquals(expected, actual)
        }
    }

    private fun viewModelWithCountries(
        dataSource: ExploreDataSource,
        config: ExploreConfig,
        countries: List<String>
    ): ExploreViewModel {
        dataSource.stub {
            onBlocking { getMerchantCountries() } doReturn countries
            on { observePhysicalMerchants(any(), any(), any(), any(), any(), any(), any(), any()) } doReturn
                flowOf(listOf())
        }
        val locationMock = mock<UserLocationStateInt> {
            on { getRadiusBounds(any(), any(), any()) } doReturn GeoBounds.noBounds
            onBlocking { getCountryCodeFromLocation() } doReturn "US"
        }
        val dataSyncStatus = mock<DataSyncStatusService> {
            on { getSyncProgressFlow() } doReturn flow { emit(Resource.loading(50.0)) }
            on { getCatalogGeneration() } doReturn flowOf(0)
            on { hasObservedLastError() } doReturn flow { emit(false) }
        }
        return ExploreViewModel(
            dataSource,
            locationMock,
            dataSyncStatus,
            networkState,
            config,
            mock<AnalyticsService>()
        ).also { it.init(ExploreTopic.Merchants) }
    }

    private fun configWithChosenCountry(country: String?) = mock<ExploreConfig> {
        on { selectedCountry } doReturn flowOf(country)
    }

    @Test
    fun allMode_filtersByTheChosenCountry() {
        runBlocking {
            val dataSource = mock<ExploreDataSource>()
            val viewModel = viewModelWithCountries(dataSource, configWithChosenCountry("GB"), listOf("US", "GB"))
            viewModel.setFilterMode(FilterMode.All)
            viewModel.searchBounds = GeoBounds.noBounds
            kotlinx.coroutines.delay(100)

            viewModel.boundedSearchFlow.first()

            assertEquals("GB", viewModel.selectedCountry.value)
            verify(dataSource)
                .observePhysicalMerchants("", "", "", DenomOption.Both, "", GeoBounds.noBounds, "", "GB")
        }
    }

    @Test
    fun nearbyMode_isNotFilteredByCountry() {
        runBlocking {
            val dataSource = mock<ExploreDataSource>()
            val viewModel = viewModelWithCountries(dataSource, configWithChosenCountry("GB"), listOf("US", "GB"))
            viewModel.setFilterMode(FilterMode.Nearby)
            viewModel.searchBounds = GeoBounds.noBounds
            kotlinx.coroutines.delay(100)

            viewModel.boundedSearchFlow.first()

            assertEquals("GB", viewModel.selectedCountry.value)
            verify(dataSource)
                .observePhysicalMerchants("", "", "", DenomOption.Both, "", GeoBounds.noBounds, "", "")
        }
    }

    @Test
    fun allCountriesDefault_isNotSaved_aPickIsAndResetForgetsIt() {
        runBlocking {
            val config = configWithChosenCountry(null)
            val viewModel = viewModelWithCountries(mock<ExploreDataSource>(), config, listOf("US", "GB"))
            kotlinx.coroutines.delay(100)

            assertEquals("", viewModel.selectedCountry.value)
            assertEquals(listOf("US", "GB"), viewModel.countries.value)
            verify(config, never()).setSelectedCountry(anyOrNull())

            viewModel.setCountry("GB")
            verify(config).setSelectedCountry("GB")

            viewModel.setCountry(null)
            verify(config).setSelectedCountry(null)
        }
    }

    @Test
    fun noPickedCountry_showsEveryCountryWhateverIsDetected() {
        runBlocking {
            val config = configWithChosenCountry(null)
            val network = mock<NetworkStateInt> {
                on { isConnected } doReturn MutableStateFlow(true)
                on { observeCountryFromIP() } doReturn flowOf("GB")
            }
            val dataSource = mock<ExploreDataSource> {
                onBlocking { getMerchantCountries() } doReturn listOf("US", "GB")
                on { observePhysicalMerchants(any(), any(), any(), any(), any(), any(), any(), any()) } doReturn
                    flowOf(listOf())
            }
            val locationMock = mock<UserLocationStateInt> {
                on { getRadiusBounds(any(), any(), any()) } doReturn GeoBounds.noBounds
            }
            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                syncStatusOf(MutableStateFlow(Resource.loading(50.0))),
                network,
                config,
                mock<AnalyticsService>()
            ).also { it.init(ExploreTopic.Merchants) }
            viewModel.setFilterMode(FilterMode.All)
            viewModel.searchBounds = GeoBounds.noBounds
            kotlinx.coroutines.delay(100)

            viewModel.boundedSearchFlow.first()

            assertEquals("GB", viewModel.location.value)
            assertEquals("", viewModel.selectedCountry.value)
            verify(dataSource)
                .observePhysicalMerchants("", "", "", DenomOption.Both, "", GeoBounds.noBounds, "", "")
            verify(config, never()).setSelectedCountry(anyOrNull())
        }
    }

    @Test
    fun forgettingThePickedCountry_returnsToEveryCountry() {
        runBlocking {
            val stored = MutableStateFlow<String?>("GB")
            val config = mock<ExploreConfig> {
                on { selectedCountry } doReturn stored
                onBlocking { setSelectedCountry(anyOrNull()) } doAnswer { stored.value = it.arguments[0] as String? }
            }
            val viewModel = viewModelWithCountries(mock<ExploreDataSource>(), config, listOf("US", "GB"))
            kotlinx.coroutines.delay(100)
            assertEquals("GB", viewModel.selectedCountry.value)

            viewModel.setCountry(null)
            kotlinx.coroutines.delay(100)

            assertEquals("", viewModel.selectedCountry.value)
        }
    }

    @Test
    fun pickedCountryGoneFromTheDatabase_showsEveryCountry() {
        runBlocking {
            val viewModel =
                viewModelWithCountries(mock<ExploreDataSource>(), configWithChosenCountry("CA"), listOf("US", "GB"))
            kotlinx.coroutines.delay(100)

            assertEquals("", viewModel.selectedCountry.value)
        }
    }

    private fun syncStatusOf(
        progress: Flow<Resource<Double>>,
        catalogGeneration: Flow<Int> = flowOf(0)
    ) = mock<DataSyncStatusService> {
        on { getSyncProgressFlow() } doReturn progress
        on { getCatalogGeneration() } doReturn catalogGeneration
        on { hasObservedLastError() } doReturn flow { emit(false) }
    }

    @Test
    fun countryRead_isNotSettledUntilTheFirstReadEnds() {
        runBlocking {
            val read = kotlinx.coroutines.CompletableDeferred<List<String>>()
            val dataSource = mock<ExploreDataSource> {
                onBlocking { getMerchantCountries() } doSuspendableAnswer { read.await() }
            }
            val viewModel = ExploreViewModel(
                dataSource,
                mock<UserLocationStateInt>(),
                syncStatusOf(MutableStateFlow(Resource.success(100.0))),
                networkState,
                configWithChosenCountry("GB"),
                mock<AnalyticsService>()
            ).also { it.init(ExploreTopic.Merchants) }
            kotlinx.coroutines.delay(100)
            assertFalse(viewModel.isCountryReadSettled)

            read.complete(listOf("US", "GB"))
            kotlinx.coroutines.delay(100)

            assertTrue(viewModel.isCountryReadSettled)
        }
    }

    @Test
    fun finishedSync_reloadsTheCountriesAndResolvesTheCountryAgain() {
        runBlocking {
            val progress = MutableStateFlow(Resource.loading(50.0))
            val dataSource = mock<ExploreDataSource> {
                onBlocking { getMerchantCountries() }.doReturn(listOf(), listOf("US", "GB"))
            }
            val viewModel = ExploreViewModel(
                dataSource,
                mock<UserLocationStateInt>(),
                syncStatusOf(progress),
                networkState,
                configWithChosenCountry("GB"),
                mock<AnalyticsService>()
            ).also { it.init(ExploreTopic.Merchants) }
            kotlinx.coroutines.delay(100)
            assertEquals(listOf<String>(), viewModel.countries.value)
            assertEquals("", viewModel.selectedCountry.value)

            progress.value = Resource.loading(80.0)
            kotlinx.coroutines.delay(100)
            assertEquals(listOf<String>(), viewModel.countries.value)

            progress.value = Resource.success(100.0)
            kotlinx.coroutines.delay(100)

            assertEquals(listOf("US", "GB"), viewModel.countries.value)
            assertEquals("GB", viewModel.selectedCountry.value)
        }
    }

    private fun providersOf(vararg names: String) = names.map { name ->
        GiftCardProvider(
            merchantId = "merchant",
            provider = name,
            redeemType = "barcode",
            savingsPercentage = 0,
            active = true,
            denominationsType = "fixed",
            sourceId = "source"
        )
    }

    private fun offeredProviders(country: String?, currency: String?): List<String> = runBlocking {
        val dataSource = mock<ExploreDataSource> {
            onBlocking { getGiftCardProvidersFor(any()) } doReturn providersOf("CTX", "PiggyCards")
        }
        val viewModel = ExploreViewModel(
            dataSource,
            mock<UserLocationStateInt>(),
            syncStatusOf(MutableStateFlow(Resource.loading(50.0))),
            networkState,
            mockPreferences,
            mock<AnalyticsService>()
        )
        val merchant = Merchant(merchantId = "merchant", country = country, currency = currency).apply {
            type = MerchantType.ONLINE
        }

        viewModel.openMerchantDetails(merchant, isGrouped = true)
        val opened = (viewModel.selectedItem.value as Merchant).giftCardProviders.map { it.provider }

        merchant.giftCardProviders = providersOf("CTX", "PiggyCards")
        viewModel.updateSelectedItem(merchant)
        val updated = (viewModel.selectedItem.value as Merchant).giftCardProviders.map { it.provider }

        assertEquals(opened, updated)
        opened
    }

    @Test
    fun piggyCards_isOfferedOnlyForUsDollarMerchants() {
        val both = listOf("CTX", "PiggyCards")
        assertEquals(both, offeredProviders("US", "USD"))
        assertEquals(both, offeredProviders(null, null))
        assertEquals(both, offeredProviders("", " "))

        assertEquals(listOf("CTX"), offeredProviders("GB", "GBP"))
        assertEquals(listOf("CTX"), offeredProviders("GB", "USD"))
        assertEquals(listOf("CTX"), offeredProviders("US", "EUR"))
        assertEquals(listOf("CTX"), offeredProviders("GB", null))
        assertEquals(listOf("CTX"), offeredProviders(null, "GBP"))
    }
    @Test
    fun countryNames_mapEachNameToItsCountryInNameOrder() {
        val names = ExploreViewModel.countryNames(listOf("US", "GB", "DE", "AE"), Locale.ENGLISH)

        assertEquals(listOf("Germany", "United Arab Emirates", "United Kingdom", "United States"), names.keys.toList())
        assertEquals(listOf("DE", "AE", "GB", "US"), names.values.toList())
        // A search for "united k" leaves one row at index 0; the name, not the index, gives the country
        assertEquals("GB", names["United Kingdom"])
        assertEquals("US", names["United States"])
        assertNull(names["Atlantis"])

        val german = ExploreViewModel.countryNames(listOf("US", "GB", "DE", "AT"), Locale.GERMAN)
        assertEquals(listOf("DE", "AT", "GB", "US"), german.values.toList())
        assertEquals("AT", german["Österreich"])
    }

    @Test
    fun pagedList_isOrderedAroundTheResolvedUserCountry() {
        runBlocking {
            // Never the device's own country, so the two cannot be told apart by accident
            val userCountry = if (Locale.getDefault().country == "JP") "KR" else "JP"
            val network = mock<NetworkStateInt> {
                on { isConnected } doReturn MutableStateFlow(true)
                on { observeCountryFromIP() } doReturn flowOf(userCountry)
            }
            val dataSource = mock<ExploreDataSource> {
                onBlocking { getMerchantCountries() } doReturn listOf("US", "GB")
                onBlocking {
                    getMerchantsResultCount(any(), any(), any(), any(), any(), any(), any(), any())
                } doReturn 1
                on {
                    observeMerchantsPaging(
                        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
                    )
                } doAnswer { TestPagingSource() }
            }
            val locationMock = mock<UserLocationStateInt> {
                on { getRadiusBounds(any(), any(), any()) } doReturn GeoBounds.noBounds
            }
            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                syncStatusOf(MutableStateFlow(Resource.success(100.0))),
                network,
                mockPreferences,
                mock<AnalyticsService>()
            ).also { it.init(ExploreTopic.Merchants) }
            kotlinx.coroutines.delay(200)
            viewModel.setFilterMode(FilterMode.All)
            viewModel.searchBounds = GeoBounds.noBounds
            kotlinx.coroutines.delay(1000)

            // Only the order follows the user's country: the list itself still shows every country
            verify(dataSource, atLeastOnce()).observeMerchantsPaging(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(""), eq(userCountry)
            )
            verify(dataSource, never()).observeMerchantsPaging(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                eq(Locale.getDefault().country)
            )
        }
    }

    @Test
    fun onlyASyncThatReplacedTheDatabase_readsTheListCountAndMapAgain() {
        runBlocking {
            val progress = MutableStateFlow(Resource.loading(50.0))
            val catalogGeneration = MutableStateFlow(0)
            val dataSource = mock<ExploreDataSource> {
                onBlocking { getMerchantCountries() } doReturn listOf("US")
                onBlocking {
                    getMerchantsResultCount(any(), any(), any(), any(), any(), any(), any(), any())
                } doReturn 1
                on {
                    observeMerchantsPaging(
                        any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
                    )
                } doAnswer { TestPagingSource() }
                on { observePhysicalMerchants(any(), any(), any(), any(), any(), any(), any(), any()) } doReturn
                    flowOf(listOf())
            }
            val locationMock = mock<UserLocationStateInt> {
                on { getRadiusBounds(any(), any(), any()) } doReturn GeoBounds.noBounds
            }
            val viewModel = ExploreViewModel(
                dataSource,
                locationMock,
                syncStatusOf(progress, catalogGeneration),
                networkState,
                mockPreferences,
                mock<AnalyticsService>()
            ).also { it.init(ExploreTopic.Merchants) }
            viewModel.setFilterMode(FilterMode.All)
            viewModel.searchBounds = GeoBounds.noBounds
            val mapResults = mutableListOf<List<SearchResult>>()
            val mapJob = launch(Dispatchers.Unconfined) { viewModel.boundedSearchFlow.collect { mapResults.add(it) } }
            kotlinx.coroutines.delay(1000)

            verify(dataSource, times(1)).getMerchantCountries()
            verify(dataSource, times(1))
                .getMerchantsResultCount(any(), any(), any(), any(), any(), any(), any(), any())
            verify(dataSource, times(1))
                .observePhysicalMerchants(any(), any(), any(), any(), any(), any(), any(), any())
            verify(dataSource, times(1)).observeMerchantsPaging(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )

            // The sync found the local data up to date: the list on screen stays as it is
            progress.value = Resource.success(100.0)
            kotlinx.coroutines.delay(1000)

            verify(dataSource, times(1))
                .getMerchantsResultCount(any(), any(), any(), any(), any(), any(), any(), any())
            verify(dataSource, times(1))
                .observePhysicalMerchants(any(), any(), any(), any(), any(), any(), any(), any())
            verify(dataSource, times(1)).observeMerchantsPaging(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )

            catalogGeneration.value = 1
            kotlinx.coroutines.delay(1000)

            assertEquals("", viewModel.selectedCountry.value)
            verify(dataSource, times(3)).getMerchantCountries()
            verify(dataSource, times(2))
                .getMerchantsResultCount(any(), any(), any(), any(), any(), any(), any(), any())
            verify(dataSource, times(2))
                .observePhysicalMerchants(any(), any(), any(), any(), any(), any(), any(), any())
            verify(dataSource, times(2)).observeMerchantsPaging(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
            mapJob.cancel()
        }
    }
}
