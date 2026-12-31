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

package org.dash.wallet.common.util

import org.dash.wallet.common.money.DashNetworks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogPrivacyTest {
    @Test
    fun fullDetail_onlyOnAKnownTestNetwork() {
        assertTrue(LogPrivacy.fullDetail(DashNetworks.TESTNET))
        assertTrue(LogPrivacy.fullDetail("org.dash.dev"))
        assertTrue(LogPrivacy.fullDetail("org.dash.dev.sakura"))
        assertFalse(LogPrivacy.fullDetail(DashNetworks.MAINNET))
        // Anything unknown is treated as mainnet.
        assertFalse(LogPrivacy.fullDetail(null))
        assertFalse(LogPrivacy.fullDetail(""))
        assertFalse(LogPrivacy.fullDetail("unknown"))
        assertFalse(LogPrivacy.fullDetail("org.bitcoin.production"))
        assertFalse(LogPrivacy.fullDetail("org.dash.development"))
    }

    @Test
    fun value_isFullOnATestNetwork_andALengthOnMainnet() {
        assertEquals("1234-5678", LogPrivacy.value("1234-5678", fullDetail = true))
        assertEquals("<9 chars>", LogPrivacy.value("1234-5678", fullDetail = false))
        assertEquals("null", LogPrivacy.value(null, fullDetail = false))
    }

    @Test
    fun url_isFullOnATestNetwork_andSchemeAndHostOnMainnet() {
        val url = "https://merchant.example/i/abc123?token=secret"
        assertEquals(url, LogPrivacy.url(url, fullDetail = true))
        assertEquals("https://merchant.example", LogPrivacy.url(url, fullDetail = false))
        assertEquals("<9 chars>", LogPrivacy.url("not a url", fullDetail = false))
        assertEquals("null", LogPrivacy.url(null, fullDetail = false))
    }

    @Test
    fun url_isShortenedByDefault_andNeverKeepsAUserAndPassword() {
        assertEquals("https://merchant.example", LogPrivacy.url("https://user:pass@merchant.example:8443/i/abc?t=1"))
        assertEquals("<28 chars>", LogPrivacy.url("bt:AABBCCDDEEFF/invoice/1234"))
    }
}
