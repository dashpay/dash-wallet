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

package de.schildbach.wallet.ui.shielded

import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/** Formatting helpers backing the More-screen balance cards. */
class ShieldedUiFormatTest {

    @Test
    fun `compact credits uses magnitude suffixes`() {
        // 1 DASH = 1e11 credits
        assertEquals("100B", Dash.parse("1").toCompactCreditsString())
        assertEquals("115.5B", Dash.parse("1.155").toCompactCreditsString())
        assertEquals("11.6T", Dash.parse("115.5").toCompactCreditsString())
        assertEquals("50M", Dash.parse("0.0005").toCompactCreditsString())
        assertEquals("1K", Dash.parse("0.00000001").toCompactCreditsString()) // 1 duff
        assertEquals("0", Dash.ZERO.toCompactCreditsString())
    }

    @Test
    fun `dash display string keeps two decimals minimum`() {
        assertEquals("2.00", Dash.parse("2").toDisplayString())
        assertEquals("115.50", Dash.parse("115.5").toDisplayString())
    }

    @Test
    fun `fiat display without code rounds to two decimals`() {
        // MO-1111: the amount-entry secondary line must round like the rest of the
        // app (e.g. the confirm sheet), not show raw conversion precision. The
        // underlying format is locale-dependent, so pin it for a deterministic result.
        val originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            assertEquals("232.74", Fiat.parseFiat("USD", "232.7405").toDisplayNoCode())
            assertEquals("0.93", Fiat.parseFiat("USD", "0.93").toDisplayNoCode())
            assertEquals("5.00", Fiat.parseFiat("USD", "5").toDisplayNoCode())
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `fiat two-decimal keypad string stays locale-neutral`() {
        // Pre-review round 8 (finding 2): onMaxClick/onCurrencySelected write this text into the
        // EDITABLE keypad field, which processAmountKeyInput/parseDecimalOrNull always parse with
        // a literal '.' — unlike toDisplayNoCode() (device-locale, e.g. "300,03" on a
        // comma-decimal device), this format must never depend on the default locale.
        val originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            assertEquals("300.03", Fiat.parseFiat("USD", "300.0297").toKeypadStringTwoDecimals())
            assertEquals("5.00", Fiat.parseFiat("USD", "5").toKeypadStringTwoDecimals())
            assertEquals("0", Fiat.parseFiat("USD", "0").toKeypadStringTwoDecimals())
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `conversions that do not fit or mix currencies are null, never a crash`() {
        val usd = Fiat.parseFiat("USD", "30")
        // 4 000 000 000 DASH at $30 is more fiat units than a Long holds.
        assertEquals(null, Dash.parse("4000000000").toFiatAt(usd))
        assertEquals(Fiat.parseFiat("USD", "30"), Dash.parse("1").toFiatAt(usd))
        // More duffs than a Long holds (the largest fiat amount at a tiny rate).
        assertEquals(null, Fiat.valueOf("USD", Long.MAX_VALUE).toDashAt(Fiat.parseFiat("USD", "0.0001")))
        // A fiat in another currency than the rate's (a rate not yet updated after a currency change).
        assertEquals(null, Fiat.parseFiat("EUR", "30").toDashAt(usd))
        assertEquals(Dash.parse("1"), Fiat.parseFiat("USD", "30").toDashAt(usd))
    }

    @Test
    fun `a rate that is not positive is no rate, never a crash`() {
        listOf("0", "-30").forEach { rate ->
            assertEquals(null, Dash.parse("1").toFiatAt(Fiat.parseFiat("USD", rate)))
            assertEquals(null, Dash.ZERO.toFiatAt(Fiat.parseFiat("USD", rate)))
            assertEquals(null, Fiat.parseFiat("USD", "30").toDashAt(Fiat.parseFiat("USD", rate)))
        }
    }
}
