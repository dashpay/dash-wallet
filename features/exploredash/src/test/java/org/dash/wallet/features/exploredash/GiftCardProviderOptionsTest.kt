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
import androidx.test.core.app.ApplicationProvider
import org.dash.wallet.features.exploredash.data.dashspend.GiftCardProvider
import org.dash.wallet.features.exploredash.ui.explore.GiftCardProviderOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The provider rows of a merchant's details screen (MO-1184). */
@RunWith(RobolectricTestRunner::class)
class GiftCardProviderOptionsTest {
    private companion object {
        const val CTX = "CTX"
        const val PIGGY = "PiggyCards"
        const val CARDS_RELAY = "CardsRelay"
        const val FIXED = "fixed"
        const val FLEXIBLE = "min-max"
    }

    private var nextId = 1L

    private fun offer(
        provider: String,
        savings: Int = 0,
        active: Boolean = true,
        type: String = FIXED
    ) = GiftCardProvider(
        id = nextId++,
        merchantId = "merchant",
        provider = provider,
        redeemType = "barcode",
        savingsPercentage = savings,
        active = active,
        denominationsType = type,
        sourceId = "$provider-$nextId"
    )

    @Test
    fun rows_areCtxThenPiggyCardsThenCardsRelay() {
        val rows = GiftCardProviderOptions.forDetails(listOf(offer(CARDS_RELAY), offer(PIGGY), offer(CTX)))

        assertEquals(listOf(CTX, PIGGY, CARDS_RELAY), rows.map { it.provider })
    }

    @Test
    fun unknownProvider_comesLast() {
        val rows = GiftCardProviderOptions.forDetails(listOf(offer("Other"), offer(CARDS_RELAY), offer(CTX)))

        assertEquals(listOf(CTX, CARDS_RELAY, "Other"), rows.map { it.provider })
    }

    @Test
    fun ctxAndPiggyCardsRows_areUnchanged() {
        val ctx = offer(CTX, savings = 380)
        val piggy = offer(PIGGY, savings = 450, type = FLEXIBLE)

        assertEquals(listOf(ctx, piggy), GiftCardProviderOptions.forDetails(listOf(ctx, piggy)))
        assertEquals(ctx, GiftCardProviderOptions.defaultSelection(listOf(ctx, piggy)))
    }

    @Test
    fun defaultSelection_isNeverADisabledEntryWhenAnotherCanBeBought() {
        val disabledCtx = offer(CTX, active = false)
        val cardsRelay = offer(CARDS_RELAY)

        assertEquals(cardsRelay, GiftCardProviderOptions.defaultSelection(listOf(disabledCtx, cardsRelay)))

        val disabledCardsRelay = offer(CARDS_RELAY, active = false)
        val ctx = offer(CTX)
        assertEquals(ctx, GiftCardProviderOptions.defaultSelection(listOf(disabledCardsRelay, ctx)))
    }

    @Test
    fun defaultSelection_fallsBackToTheFirstRowWhenNoneCanBeBought() {
        val cardsRelay = offer(CARDS_RELAY, active = false)
        val piggy = offer(PIGGY, active = false)

        assertEquals(piggy, GiftCardProviderOptions.defaultSelection(listOf(cardsRelay, piggy)))
        assertNull(GiftCardProviderOptions.defaultSelection(emptyList()))
    }

    @Test
    fun refresh_keepsTheUsersChoiceWhileItCanBeBought() {
        val ctx = offer(CTX)
        val cardsRelay = offer(CARDS_RELAY, savings = 300)

        assertEquals(cardsRelay, GiftCardProviderOptions.keepOrDefault(CARDS_RELAY, listOf(ctx, cardsRelay)))
        assertEquals(ctx, GiftCardProviderOptions.keepOrDefault(CTX, listOf(ctx, cardsRelay)))
    }

    @Test
    fun refresh_replacesAChoiceThatCanNoLongerBeBought() {
        val ctx = offer(CTX)
        val disabledCardsRelay = offer(CARDS_RELAY, active = false)

        assertEquals(ctx, GiftCardProviderOptions.keepOrDefault(CARDS_RELAY, listOf(ctx, disabledCardsRelay)))
        // a provider the merchant doesn't have
        assertEquals(ctx, GiftCardProviderOptions.keepOrDefault(PIGGY, listOf(disabledCardsRelay, ctx)))
        assertNull(GiftCardProviderOptions.keepOrDefault(CTX, emptyList()))
    }

    @Test
    fun everyProvider_hasItsLogo() {
        assertEquals(R.drawable.ic_ctx_logo_small, GiftCardProviderOptions.smallLogo(CTX))
        assertEquals(R.drawable.ic_piggy_cards_small, GiftCardProviderOptions.smallLogo(PIGGY))
        assertEquals(R.drawable.ic_cardsrelay_small, GiftCardProviderOptions.smallLogo(CARDS_RELAY))
        assertNull(GiftCardProviderOptions.smallLogo("Other"))
    }

    @Test
    fun savings_areSignedBasisPoints() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        assertEquals("-2.5%", GiftCardProviderOptions.savingsText(context, offer(CARDS_RELAY, savings = 250)))
        assertEquals("-10%", GiftCardProviderOptions.savingsText(context, offer(CARDS_RELAY, savings = 1000)))
        assertEquals("-0.71%", GiftCardProviderOptions.savingsText(context, offer(CARDS_RELAY, savings = 71)))
        assertEquals("0%", GiftCardProviderOptions.savingsText(context, offer(CARDS_RELAY, savings = 0)))
        // a premium card, priced above face value
        assertEquals("fee 9.2%", GiftCardProviderOptions.savingsText(context, offer(CARDS_RELAY, savings = -920)))
    }
}
