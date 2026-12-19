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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import org.bitcoinj.core.Coin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a Home history row renders its amount sign and route pill from the display cache. */
class TransactionAdapterRowRenderingTest {

    @Test
    fun amountSign_signedRows_andNoneForSignlessOrZero() {
        assertEquals("+", historyAmountSign(Coin.valueOf(5), signless = false))
        assertEquals("−", historyAmountSign(Coin.valueOf(-5), signless = false))
        assertNull(historyAmountSign(Coin.ZERO, signless = false))
        // An internal move shows no sign whatever its stored sign.
        assertNull(historyAmountSign(Coin.valueOf(-5), signless = true))
        assertNull(historyAmountSign(Coin.valueOf(5), signless = true))
    }

    private fun entry(routeLabel: String?, signless: Boolean) = TxDisplayCacheEntry(
        rowId = "shielded:0:${"ab".repeat(32)}",
        title = "Internal Transfer",
        valueSatoshis = -5_000L,
        iconType = TxDisplayCacheEntry.ICON_INTERNAL,
        iconBgType = TxDisplayCacheEntry.BG_SENT,
        statusText = "Pending",
        comment = "",
        transactionAmount = 1,
        time = 1_000L,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = null,
        exchangeRateFiatValue = null,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = null,
        source = TxDisplayCacheEntry.SOURCE_SHIELDED,
        routeLabel = routeLabel,
        signless = signless
    )

    @Test
    fun cachedRow_carriesRouteSignlessAndStatus_toTheRowView() {
        val row = entry("Shielded → Transparent", signless = true).toTransactionRowView()
        assertEquals("Shielded → Transparent", row.routeLabel)
        assertTrue(row.signless)
        assertEquals("Pending", row.statusText)
        // The stored value keeps its sign for every consumer; only rendering drops it.
        assertEquals(Coin.valueOf(-5_000L), row.value)

        val plain = entry(routeLabel = "", signless = false).toTransactionRowView()
        assertNull(plain.routeLabel)
        assertFalse(plain.signless)
    }
}
