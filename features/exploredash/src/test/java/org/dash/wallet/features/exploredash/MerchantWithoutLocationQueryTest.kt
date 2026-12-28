/*
 * Copyright 2026 Dash Core Group.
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

import android.content.Context
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.dash.wallet.features.exploredash.data.explore.MerchantAtmDataSource
import org.dash.wallet.features.exploredash.data.explore.model.GeoBounds
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.data.explore.model.MerchantType
import org.dash.wallet.features.exploredash.data.explore.model.SortOption
import org.dash.wallet.features.exploredash.ui.explore.DenomOption
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Merchants whose card works in stores that nobody lists have NULL coordinates: they belong in the All tab, after
 * every merchant with a distance, and not around the user.
 */
@RunWith(RobolectricTestRunner::class)
class MerchantWithoutLocationQueryTest {
    private lateinit var database: ExploreDatabase
    private lateinit var dataSource: MerchantAtmDataSource

    private companion object {
        const val USER_LAT = 30.0
        const val USER_LNG = -97.0
        val aroundTheUser = GeoBounds(31.0, -96.0, 29.0, -98.0, USER_LAT, USER_LNG)
        val byDistance = listOf("Near", "Chain", "Online", "InStoreOnly", "StoreAndOnline")
        val byName = byDistance.sorted()
    }

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, ExploreDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dataSource = MerchantAtmDataSource(database.merchantDao(), database.atmDao(), database.giftCardProviderDao())

        merchant("InStoreOnly", MerchantType.PHYSICAL, null, null)
        merchant("StoreAndOnline", MerchantType.BOTH, null, null)
        merchant("Online", MerchantType.ONLINE, 0.0, 0.0)
        merchant("Near", MerchantType.PHYSICAL, 30.1, -97.1)
        // one of its stores has no coordinates
        merchant("Chain", MerchantType.PHYSICAL, 45.0, -97.0)
        merchant("Chain", MerchantType.PHYSICAL, null, null)
        merchant("Chain", MerchantType.PHYSICAL, 35.0, -97.0)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun merchant(id: String, type: String, latitude: Double?, longitude: Double?) {
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO merchant (merchantId, name, type, paymentMethod, territory, active, latitude, longitude, " +
                "redeemType, denominationsType) VALUES (?, ?, ?, 'gift card', '', 1, ?, ?, 'barcode', 'fixed')",
            arrayOf(id, "Test $id", type, latitude, longitude)
        )
    }

    private suspend fun list(
        type: String,
        sortOption: SortOption = SortOption.Distance,
        bounds: GeoBounds = GeoBounds.noBounds,
        query: String = ""
    ): List<Merchant> {
        val source = dataSource.observeMerchantsPaging(
            query, "", type, "", DenomOption.Both, "", bounds, sortOption, USER_LAT, USER_LNG, false
        )
        val page = source.load(PagingSource.LoadParams.Refresh(null, 100, false)) as PagingSource.LoadResult.Page
        return page.data.mapNotNull { it.merchant }
    }

    /** The ids of the list, and of the same search, whose sizes must be the tab's count. */
    private suspend fun ids(
        type: String,
        sortOption: SortOption = SortOption.Distance,
        bounds: GeoBounds = GeoBounds.noBounds
    ): List<String?> {
        val listed = list(type, sortOption, bounds).map { it.merchantId }
        assertEquals(listed, list(type, sortOption, bounds, "Test").map { it.merchantId })

        listOf("", "Test").forEach { query ->
            val count = dataSource.getMerchantsResultCount(query, "", type, "", DenomOption.Both, "", bounds)
            assertEquals(listed.size, count)
        }
        return listed
    }

    @Test
    fun allTab_listsThem_afterEveryMerchantWithADistance() = runTest {
        assertEquals(byDistance, ids(MerchantType.BOTH))
    }

    @Test
    fun allTab_byName_listsThemInOrder() = runTest {
        assertEquals(byName, ids(MerchantType.BOTH, SortOption.Name))
    }

    @Test
    fun onlineTab_listsOnlyThoseThatAlsoSellOnline() = runTest {
        assertEquals(listOf("Online", "StoreAndOnline"), ids(MerchantType.ONLINE, SortOption.Name))
    }

    @Test
    fun aroundTheUser_leavesThemOut() = runTest {
        assertEquals(listOf("Near"), ids(MerchantType.PHYSICAL, bounds = aroundTheUser))
    }

    @Test
    fun physicalMerchantsWithoutBounds_includeThem() = runTest {
        assertEquals(byDistance - "Online", ids(MerchantType.PHYSICAL))
    }

    @Test
    fun aChain_isStillShownByItsNearestStore() = runTest {
        assertEquals(35.0, list(MerchantType.BOTH).single { it.merchantId == "Chain" }.latitude)
    }

    @Test
    fun theUngroupedList_sortsThemLastToo() = runTest {
        val listed = database.merchantDao().getByTerritory(
            "", "", "", listOf(MerchantType.PHYSICAL), "", "", "", SortOption.Distance.ordinal, USER_LAT, USER_LNG, 100
        )

        assertEquals(listOf(30.1, 35.0, 45.0, null, null), listed.map { it.latitude })
    }
}
