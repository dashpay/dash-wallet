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

import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.features.exploredash.repository.CTXSpendException
import org.dash.wallet.features.exploredash.repository.CardsRelaySignInError
import org.dash.wallet.features.exploredash.repository.RetryWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CardsRelaySignInErrorTest {
    private fun cardsRelay(status: Int, body: String?, path: String = "/verify-email") =
        CTXSpendException("CardsRelay error $status POST $path", ServiceName.CardsRelay, status, body)

    @Test
    fun aWrongCode_carriesTheAttemptsLeft() {
        val ex = cardsRelay(400, """{"code":"CODE_INVALID","message":"Invalid code","attemptsLeft":2}""")
        assertEquals(CardsRelaySignInError.CodeInvalid(2), CardsRelaySignInError.of(ex))
    }

    @Test
    fun aWrongCode_withoutAttemptsLeft_orANegativeCount() {
        assertEquals(
            CardsRelaySignInError.CodeInvalid(null),
            CardsRelaySignInError.of(cardsRelay(400, """{"code":"CODE_INVALID"}"""))
        )
        assertEquals(
            CardsRelaySignInError.CodeInvalid(0),
            CardsRelaySignInError.of(cardsRelay(400, """{"code":"CODE_INVALID","attemptsLeft":-1}"""))
        )
    }

    @Test
    fun anExpiredCode_offersANewOne() {
        val ex = cardsRelay(400, """{"code":"CODE_EXPIRED","message":"Code expired"}""")
        assertEquals(CardsRelaySignInError.CodeExpired, CardsRelaySignInError.of(ex))
    }

    @Test
    fun tooManyAttempts_andRateLimited_carryTheWait() {
        assertEquals(
            CardsRelaySignInError.TooManyAttempts(RetryWait(900)),
            CardsRelaySignInError.of(cardsRelay(429, """{"code":"TOO_MANY_ATTEMPTS","retryAfter":900}"""))
        )
        assertEquals(
            CardsRelaySignInError.RateLimited(RetryWait(45)),
            CardsRelaySignInError.of(cardsRelay(429, """{"code":"RATE_LIMITED","retryAfter":45}""", "/login"))
        )
        assertEquals(
            CardsRelaySignInError.RateLimited(null),
            CardsRelaySignInError.of(cardsRelay(429, """{"code":"RATE_LIMITED"}""", "/login"))
        )
        assertEquals(
            CardsRelaySignInError.TooManyAttempts(null),
            CardsRelaySignInError.of(cardsRelay(429, """{"code":"TOO_MANY_ATTEMPTS","retryAfter":0}"""))
        )
    }

    @Test
    fun a503_isTemporary() {
        assertEquals(
            CardsRelaySignInError.TemporarilyUnavailable,
            CardsRelaySignInError.of(cardsRelay(503, """{"code":"SERVICE_UNAVAILABLE"}"""))
        )
        assertEquals(CardsRelaySignInError.TemporarilyUnavailable, CardsRelaySignInError.of(cardsRelay(503, "")))
    }

    @Test
    fun aValidationError_isInvalidInput() {
        val ex = cardsRelay(400, """{"code":"VALIDATION_ERROR","fields":{"email":"invalid"}}""", "/login")
        assertEquals(CardsRelaySignInError.InvalidInput, CardsRelaySignInError.of(ex))
    }

    @Test
    fun branchesOnTheCode_notTheMessage() {
        assertNull(CardsRelaySignInError.of(cardsRelay(400, """{"message":"CODE_EXPIRED"}""")))
        assertNull(CardsRelaySignInError.of(cardsRelay(400, "Bad Request")))
        assertNull(CardsRelaySignInError.of(cardsRelay(400, null)))
    }

    @Test
    fun otherProviders_andOtherFailures_areNotMapped() {
        val ctx = CTXSpendException("CTX error", ServiceName.CTXSpend, 400, """{"code":"CODE_EXPIRED"}""")
        assertNull(CardsRelaySignInError.of(ctx))
        assertNull(CardsRelaySignInError.of(IOException("timeout")))
        assertNull(CardsRelaySignInError.of(CTXSpendException("no status", ServiceName.CardsRelay)))
    }

    @Test
    fun theWait_isShownInSecondsUnderAMinute_elseInWholeMinutesRoundedUp() {
        assertEquals(30, RetryWait(30).amount)
        assertFalse(RetryWait(59).inMinutes)
        assertTrue(RetryWait(60).inMinutes)
        assertEquals(1, RetryWait(60).amount)
        assertEquals(2, RetryWait(61).amount)
        assertEquals(60, RetryWait(3600).amount)
        assertEquals(Int.MAX_VALUE / 60 + 1, RetryWait(Int.MAX_VALUE).amount)
        assertNull(RetryWait.of(null))
        assertNull(RetryWait.of(-5))
    }
}
