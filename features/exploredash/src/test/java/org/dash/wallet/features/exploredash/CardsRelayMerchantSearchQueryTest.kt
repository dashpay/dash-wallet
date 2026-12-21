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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.dash.wallet.features.exploredash.data.explore.model.Merchant
import org.dash.wallet.features.exploredash.data.explore.model.MerchantInfo
import org.dash.wallet.features.exploredash.data.explore.model.MerchantType
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.dash.wallet.features.exploredash.ui.explore.GiftCardProviderOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * CardsRelay merchants in the merchant list and search (MO-1184): merchants only CardsRelay offers and premium
 * cards (negative savings) are listed, and a merchant's discount is its best active offer.
 */
@RunWith(RobolectricTestRunner::class)
class CardsRelayMerchantSearchQueryTest {
    private lateinit var database: ExploreDatabase

    private companion object {
        const val CTX = "CTX"
        const val PIGGY = "PiggyCards"
        const val CARDS_RELAY = "CardsRelay"
        const val EVERY_PROVIDER = ""
    }

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, ExploreDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        // Only CardsRelay sells it, at a premium: 3.1% above face value.
        merchant("Google Play")
        offer("Google Play", CARDS_RELAY, -310)
        // Only CardsRelay sells it, at a discount.
        merchant("Mock Number")
        offer("Mock Number", CARDS_RELAY, 70)
        // The buyable CTX offer is 0%; the 2.1% CardsRelay offer is inactive (Applebee's on testnet, 15 Dec).
        merchant("Applebees")
        offer("Applebees", CTX, 0)
        offer("Applebees", CARDS_RELAY, 210, active = false)
        // CTX, PiggyCards and CardsRelay, all active: the best of the three.
        merchant("Sephora")
        offer("Sephora", CTX, 380)
        offer("Sephora", PIGGY, 450)
        offer("Sephora", CARDS_RELAY, 260)
        // No active offer: keeps its best offer, as before.
        merchant("Discord Nitro")
        offer("Discord Nitro", CARDS_RELAY, 150, active = false)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun merchant(id: String) {
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO merchant (merchantId, name, type, paymentMethod, territory, active, latitude, " +
                "longitude, redeemType, denominationsType) VALUES (?, ?, 'online', ?, 'Texas', 1, 30.0, -97.0, " +
                "'barcode', 'fixed')",
            arrayOf(id, id, PaymentMethod.GIFT_CARD)
        )
    }

    private fun offer(
        merchantId: String,
        provider: String,
        savingsBasisPoints: Int,
        active: Boolean = true,
        denominationsType: String = "fixed",
        sourceId: String = "$provider-$merchantId"
    ) {
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO gift_card_providers (merchantId, provider, redeemType, savingsPercentage, active, " +
                "denominationsType, sourceId) VALUES (?, ?, 'barcode', ?, ?, ?, ?)",
            arrayOf(merchantId, provider, savingsBasisPoints, if (active) 1 else 0, denominationsType, sourceId)
        )
    }

    private suspend fun list(provider: String = EVERY_PROVIDER, sortByDiscount: Boolean = false): List<Merchant> =
        database.merchantDao().getByTerritory(
            merchantId = "",
            source = "",
            territoryFilter = "Texas",
            types = listOf(MerchantType.ONLINE),
            paymentMethod = "",
            denomType = "",
            provider = provider,
            sortOption = if (sortByDiscount) 2 else 0,
            anchorLat = 0.0,
            anchorLng = 0.0,
            limit = 100
        )

    private suspend fun search(text: String, provider: String = EVERY_PROVIDER): List<String> =
        database.merchantDao().searchByTerritory(
            query = "\"$text*\"",
            territoryFilter = "",
            excludeType = "",
            paymentMethod = "",
            denomType = "",
            provider = provider
        ).first().map { it.merchantId.orEmpty() }

    private suspend fun PagingSource<Int, MerchantInfo>.firstPage(): List<Merchant> {
        val page = load(PagingSource.LoadParams.Refresh(null, 100, false)) as PagingSource.LoadResult.Page
        return page.data.mapNotNull { it.merchant }
    }

    private fun List<Merchant>.discounts(): Map<String, Int?> =
        associate { it.merchantId.orEmpty() to it.savingsPercentage }

    @Test
    fun search_findsMerchantsOnlyCardsRelayOffers() = runTest {
        assertEquals(listOf("Mock Number"), search("Mock"))
        assertEquals(listOf("Google Play"), search("Google"))
        assertEquals(listOf("Google Play"), search("Google", CARDS_RELAY))
    }

    @Test
    fun premiumCards_areListedWithTheirNegativeSavings() = runTest {
        val discounts = list().discounts()

        assertEquals(-310, discounts["Google Play"])
        assertEquals(-310, list(CARDS_RELAY).discounts()["Google Play"])
    }

    @Test
    fun discount_isTheBestActiveOffer() = runTest {
        val discounts = list().discounts()

        assertEquals(0, discounts["Applebees"])
        assertEquals(450, discounts["Sephora"])
        assertEquals(70, discounts["Mock Number"])
    }

    @Test
    fun merchantWithNoActiveOffer_keepsItsBestOffer() = runTest {
        assertEquals(150, list().discounts()["Discord Nitro"])
    }

    @Test
    fun sortByDiscount_ranksByTheBestActiveOffer() = runTest {
        assertEquals(
            listOf("Sephora", "Discord Nitro", "Mock Number", "Applebees", "Google Play"),
            list(sortByDiscount = true).map { it.merchantId }
        )
    }

    @Test
    fun groupedPages_useTheSameDiscount() = runTest {
        val merchants = database.merchantDao().pagingGetGrouped(
            types = listOf(MerchantType.ONLINE),
            paymentMethod = "",
            denomType = "",
            provider = EVERY_PROVIDER,
            sortByDiscount = true,
            anchorLat = 0.0,
            anchorLng = 0.0
        ).firstPage()

        assertEquals(
            listOf("Sephora", "Discord Nitro", "Mock Number", "Applebees", "Google Play"),
            merchants.map { it.merchantId }
        )
        assertEquals(0, merchants.discounts()["Applebees"])
    }

    @Test
    fun checkoutLookup_picksTheEntryTheDetailsShow() = runTest {
        val dao = database.giftCardProviderDao()
        // Two entries of one provider should the sync ever publish them: (disabled range, active fixed, active range),
        // (active fixed, active fixed) and (disabled fixed, disabled range).
        offer("Dual", CARDS_RELAY, 500, active = false, denominationsType = "min-max", sourceId = "a")
        offer("Dual", CARDS_RELAY, 100, sourceId = "b")
        offer("Dual", CARDS_RELAY, 200, denominationsType = "min-max", sourceId = "c")
        offer("Tie", CARDS_RELAY, 100, sourceId = "d")
        offer("Tie", CARDS_RELAY, 200, sourceId = "e")
        offer("Off", CARDS_RELAY, 100, active = false, sourceId = "f")
        offer("Off", CARDS_RELAY, 200, active = false, denominationsType = "min-max", sourceId = "g")

        for ((merchantId, expected) in listOf("Dual" to "c", "Tie" to "d", "Off" to "g")) {
            val shown = GiftCardProviderOptions.forDetails(dao.getProvidersByMerchantId(merchantId)).single()
            val bought = dao.getProviderByMerchantId(merchantId, CARDS_RELAY)

            assertEquals(expected, shown.sourceId)
            assertEquals(shown, bought)
        }
    }
}
