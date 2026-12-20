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
import org.dash.wallet.features.exploredash.data.explore.model.MerchantInfo
import org.dash.wallet.features.exploredash.data.explore.model.MerchantType
import org.dash.wallet.features.exploredash.data.explore.model.PaymentMethod
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The merchant list's gift card provider filter (MO-1182): any set of CTX, PiggyCards and
 * CardsRelay, with the gift card type options, over merchants that pay in Dash or by gift card.
 */
@RunWith(RobolectricTestRunner::class)
class GiftCardProviderFilterQueryTest {
    private lateinit var database: ExploreDatabase

    private companion object {
        const val CTX = "CTX"
        const val PIGGY = "PiggyCards"
        const val CARDS_RELAY = "CardsRelay"
        const val FIXED = "fixed"
        const val FLEXIBLE = "min-max"
        const val ALL_PROVIDERS = ""

        val dashOnly = listOf("dash")
        val everyGiftCard = listOf(
            "cr-fixed",
            "cr-flexible",
            "cr-inactive",
            "ctx-and-cr",
            "ctx-flexible",
            "piggy-fixed"
        )
    }

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, ExploreDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        merchant("dash", PaymentMethod.DASH, "")
        merchant("ctx-flexible", PaymentMethod.GIFT_CARD, FLEXIBLE)
        offer("ctx-flexible", CTX, FLEXIBLE)
        merchant("piggy-fixed", PaymentMethod.GIFT_CARD, FIXED)
        offer("piggy-fixed", PIGGY, FIXED)
        merchant("cr-fixed", PaymentMethod.GIFT_CARD, FIXED)
        offer("cr-fixed", CARDS_RELAY, FIXED)
        merchant("cr-flexible", PaymentMethod.GIFT_CARD, FLEXIBLE)
        offer("cr-flexible", CARDS_RELAY, FLEXIBLE)
        // The only CardsRelay offer is disabled: listed with every provider, as before, but not
        // under a provider set.
        merchant("cr-inactive", PaymentMethod.GIFT_CARD, FIXED)
        offer("cr-inactive", CARDS_RELAY, FIXED, active = false)
        // A flexible CTX card and a fixed CardsRelay card under one merchant.
        merchant("ctx-and-cr", PaymentMethod.GIFT_CARD, FLEXIBLE)
        offer("ctx-and-cr", CTX, FLEXIBLE)
        offer("ctx-and-cr", CARDS_RELAY, FIXED)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun merchant(id: String, paymentMethod: String, denominationsType: String) {
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO merchant (merchantId, name, type, paymentMethod, territory, active, latitude, " +
                "longitude, redeemType, denominationsType) VALUES (?, ?, 'online', ?, 'Texas', 1, 30.0, -97.0, " +
                "'barcode', ?)",
            arrayOf(id, id, paymentMethod, denominationsType)
        )
    }

    private fun offer(merchantId: String, provider: String, denominationsType: String, active: Boolean = true) {
        database.openHelper.writableDatabase.execSQL(
            "INSERT INTO gift_card_providers (merchantId, provider, redeemType, savingsPercentage, active, " +
                "denominationsType, sourceId) VALUES (?, ?, 'barcode', 100, ?, ?, ?)",
            arrayOf(merchantId, provider, if (active) 1 else 0, denominationsType, "$provider-$merchantId")
        )
    }

    private suspend fun list(paymentMethod: String = "", provider: String, denomType: String = ""): List<String> =
        database.merchantDao().getByTerritory(
            merchantId = "",
            source = "",
            territoryFilter = "Texas",
            types = listOf(MerchantType.ONLINE),
            paymentMethod = paymentMethod,
            denomType = denomType,
            provider = provider,
            sortOption = 0,
            anchorLat = 0.0,
            anchorLng = 0.0,
            limit = 100
        ).map { it.merchantId.orEmpty() }

    private suspend fun PagingSource<Int, MerchantInfo>.firstPageIds(): List<String> {
        val page = load(PagingSource.LoadParams.Refresh(null, 100, false)) as PagingSource.LoadResult.Page
        return page.data.mapNotNull { it.merchant?.merchantId }.sorted()
    }

    @Test
    fun onlyCardsRelay_listsMerchantsWithAnActiveCardsRelayEntry() = runTest {
        assertEquals(
            listOf("cr-fixed", "cr-flexible", "ctx-and-cr"),
            list(PaymentMethod.GIFT_CARD, CARDS_RELAY)
        )
    }

    @Test
    fun ctxAndCardsRelayWithoutPiggyCards_listsEitherProvider() = runTest {
        assertEquals(
            listOf("cr-fixed", "cr-flexible", "ctx-and-cr", "ctx-flexible"),
            list(PaymentMethod.GIFT_CARD, "$CTX,$CARDS_RELAY")
        )
    }

    @Test
    fun ctxAndPiggyCards_areUnchangedByCardsRelay() = runTest {
        assertEquals(listOf("ctx-and-cr", "ctx-flexible"), list(PaymentMethod.GIFT_CARD, CTX))
        assertEquals(listOf("piggy-fixed"), list(PaymentMethod.GIFT_CARD, PIGGY))
        assertEquals(
            listOf("ctx-and-cr", "ctx-flexible", "piggy-fixed"),
            list(PaymentMethod.GIFT_CARD, "$CTX,$PIGGY")
        )
    }

    @Test
    fun everyOption_listsEveryMerchantAsBefore() = runTest {
        assertEquals((dashOnly + everyGiftCard).sorted(), list(provider = ALL_PROVIDERS))
        assertEquals(everyGiftCard, list(PaymentMethod.GIFT_CARD, ALL_PROVIDERS))
        assertEquals(dashOnly, list(PaymentMethod.DASH, ALL_PROVIDERS))
    }

    @Test
    fun giftCardTypes_applyToCardsRelayEntries() = runTest {
        assertEquals(listOf("cr-fixed", "ctx-and-cr"), list(PaymentMethod.GIFT_CARD, CARDS_RELAY, FIXED))
        assertEquals(listOf("cr-flexible"), list(PaymentMethod.GIFT_CARD, CARDS_RELAY, FLEXIBLE))
        // The CTX card of ctx-and-cr is flexible: it is listed for CTX, flexible only.
        assertEquals(listOf("ctx-and-cr", "ctx-flexible"), list(PaymentMethod.GIFT_CARD, CTX, FLEXIBLE))
        assertEquals(emptyList<String>(), list(PaymentMethod.GIFT_CARD, CTX, FIXED))
        assertEquals(
            listOf("cr-fixed", "ctx-and-cr", "piggy-fixed"),
            list(PaymentMethod.GIFT_CARD, "$PIGGY,$CARDS_RELAY", FIXED)
        )
    }

    @Test
    fun dashWithAProviderSubset_keepsDashMerchants() = runTest {
        assertEquals(listOf("cr-fixed", "cr-flexible", "ctx-and-cr", "dash"), list(provider = CARDS_RELAY))
        assertEquals(listOf("ctx-and-cr", "ctx-flexible", "dash"), list(provider = CTX))
        assertEquals(listOf("cr-fixed", "ctx-and-cr", "dash"), list(provider = CARDS_RELAY, denomType = FIXED))
    }

    @Test
    fun moreProviders_neverHideAMatchingMerchant() = runTest {
        // ctx-and-cr is flexible on its merchant row, but its CardsRelay card is fixed.
        val cardsRelayFixed = list(PaymentMethod.GIFT_CARD, CARDS_RELAY, FIXED)
        val everyProviderFixed = list(PaymentMethod.GIFT_CARD, ALL_PROVIDERS, FIXED)

        assertEquals(listOf("cr-fixed", "ctx-and-cr"), cardsRelayFixed)
        assertEquals(listOf("cr-fixed", "cr-inactive", "ctx-and-cr", "piggy-fixed"), everyProviderFixed)
        assertEquals(
            listOf("cr-flexible", "ctx-and-cr", "ctx-flexible"),
            list(PaymentMethod.GIFT_CARD, ALL_PROVIDERS, FLEXIBLE)
        )
    }

    @Test
    fun countsAndPages_followTheSameRules() = runTest {
        val dao = database.merchantDao()
        val expected = listOf("cr-fixed", "ctx-and-cr")

        assertEquals(
            expected.size,
            dao.getByTerritoryResultCount(
                "Texas",
                listOf(MerchantType.ONLINE),
                PaymentMethod.GIFT_CARD,
                FIXED,
                CARDS_RELAY
            )
        )
        assertEquals(
            expected,
            dao.pagingGetByTerritory(
                territoryFilter = "Texas",
                types = listOf(MerchantType.ONLINE),
                paymentMethod = PaymentMethod.GIFT_CARD,
                denomType = FIXED,
                provider = CARDS_RELAY,
                sortOption = 0,
                anchorLat = 0.0,
                anchorLng = 0.0,
                onlineOrder = 0,
                physicalOrder = 2
            ).firstPageIds()
        )
        assertEquals(
            expected,
            dao.pagingGetGrouped(
                types = listOf(MerchantType.ONLINE),
                paymentMethod = PaymentMethod.GIFT_CARD,
                denomType = FIXED,
                provider = CARDS_RELAY,
                sortByDiscount = false,
                anchorLat = 0.0,
                anchorLng = 0.0
            ).firstPageIds()
        )
        assertEquals(
            expected.size,
            dao.getGroupedResultCount(listOf(MerchantType.ONLINE), PaymentMethod.GIFT_CARD, FIXED, CARDS_RELAY)
        )
        assertEquals(
            expected,
            dao.observe(
                merchantId = "",
                source = "",
                excludeType = "",
                paymentMethod = PaymentMethod.GIFT_CARD,
                denomType = FIXED,
                provider = CARDS_RELAY,
                northLat = 31.0,
                eastLng = -96.0,
                southLat = 29.0,
                westLng = -98.0,
                limit = 100
            ).first().mapNotNull { it.merchantId }.sorted()
        )
    }
}
