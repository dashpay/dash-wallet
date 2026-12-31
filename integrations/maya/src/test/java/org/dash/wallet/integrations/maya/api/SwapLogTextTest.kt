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
import org.junit.Test

/** What a swap provider's error may leave in a log on any network. */
class SwapLogTextTest {
    @Test
    fun aProvidersOwnText_isLeftOut() {
        val base58 = "XnzhQwVfaKQmNLfDwLBJWKhAwjZaDQEYFf"

        listOf(
            "Cannot build transaction: 1.2345 DASH from $base58 is below 2,000" to "unrecognized error",
            "refund account alice.near does not exist" to "unrecognized error",
            "alice.near: unknown account" to "unrecognized error",
            "invalidSourceAddress: alice.near" to "invalidSourceAddress",
            "bad destination address: alice.near" to "bad destination address",
            "failed to simulate swap: 1.2345: trading is halted" to "failed to simulate swap: trading is halted"
        ).forEach { (message, expected) -> assertEquals(expected, swapErrorForLog(message)) }
    }

    @Test
    fun errorCodes_exceptionNames_andHttpStatus_stay() {
        listOf(
            "noRoutesFound" to "noRoutesFound",
            "sellAssetAmountTooSmall" to "sellAssetAmountTooSmall",
            "validation_error: alice.near" to "validation_error",
            "java.net.SocketTimeoutException: timeout" to "SocketTimeoutException",
            "com.google.gson.stream.MalformedJsonException" to "MalformedJsonException",
            "retrofit2.HttpException: HTTP 500 alice.near" to "HttpException: HTTP 500",
            "org.dash.wallet.MayaException: noRoutesFound: 1.2345" to "MayaException: noRoutesFound"
        ).forEach { (message, expected) -> assertEquals(expected, swapErrorForLog(message)) }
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
