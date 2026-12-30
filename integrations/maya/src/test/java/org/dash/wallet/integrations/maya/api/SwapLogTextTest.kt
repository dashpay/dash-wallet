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

package org.dash.wallet.integrations.maya.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** What a swap provider's error may leave in a log on any network. */
class SwapLogTextTest {
    @Test
    fun amountsAndAddresses_areMasked_andTheReasonStays() {
        val bech32 = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh"
        val base58 = "XnzhQwVfaKQmNLfDwLBJWKhAwjZaDQEYFf"

        val text = swapErrorForLog("Cannot build transaction: 1.2345 DASH from $base58 to $bech32 is below 2,000")

        listOf("1.2345", "2,000", bech32, base58).forEach { assertFalse(text, text.contains(it)) }
        assertEquals("Cannot build transaction: ██ DASH from ██ to ██ is below ██", text)
    }

    @Test
    fun errorCodes_andExceptionNames_stay() {
        listOf(
            "noRoutesFound",
            "sellAssetAmountTooSmall",
            "java.net.SocketTimeoutException: timeout",
            "com.google.gson.stream.MalformedJsonException",
            "VOUT1 is not the OP_RETURN of the swap memo"
        ).forEach { assertEquals(it, swapErrorForLog(it)) }
        assertEquals("no message", swapErrorForLog(null))
    }

    @Test
    fun aJsonBody_leavesOnlyItsErrorCodes() {
        assertEquals(
            "internalServerError, E12",
            swapErrorCodes(
                "{\"message\":\"cannot send 1.2345\",\"error\":\"internalServerError\",\"data\":{\"code\":\"E12\"}}"
            )
        )
        assertEquals("no error code", swapErrorCodes("cannot send 1.2345"))
        assertEquals("no error code", swapErrorCodes(null))
    }
}
