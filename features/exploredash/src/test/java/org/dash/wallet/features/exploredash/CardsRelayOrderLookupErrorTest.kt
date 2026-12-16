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
import org.dash.wallet.features.exploredash.repository.CardsRelayOrderLookupError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class CardsRelayOrderLookupErrorTest {
    private fun cardsRelay(status: Int, body: String?) =
        CTXSpendException("CardsRelay error $status GET /gift-cards", ServiceName.CardsRelay, status, body)

    @Test
    fun a503_keepsPolling() {
        val ex = cardsRelay(503, """{"code":"SERVICE_UNAVAILABLE"}""")
        assertEquals(CardsRelayOrderLookupError.TEMPORARY, CardsRelayOrderLookupError.of(ex, isSignedIn = true))
    }

    @Test
    fun a401_signsInAgainOnlyWhenTheRefreshDroppedTheSession() {
        val ex = cardsRelay(401, """{"code":"AUTH_INVALID"}""")
        assertEquals(CardsRelayOrderLookupError.SIGN_IN_AGAIN, CardsRelayOrderLookupError.of(ex, isSignedIn = false))
        // tokens still stored: the refresh failed for a reason that passes
        assertEquals(CardsRelayOrderLookupError.TEMPORARY, CardsRelayOrderLookupError.of(ex, isSignedIn = true))
    }

    @Test
    fun notFound_whileSignedIn_isAnotherAccount() {
        val ex = cardsRelay(404, """{"code":"NOT_FOUND","message":"Order not found"}""")
        assertEquals(CardsRelayOrderLookupError.OTHER_ACCOUNT, CardsRelayOrderLookupError.of(ex, isSignedIn = true))
        assertEquals(CardsRelayOrderLookupError.SIGN_IN_AGAIN, CardsRelayOrderLookupError.of(ex, isSignedIn = false))
        // a bare 404 is NOT_FOUND too
        assertEquals(
            CardsRelayOrderLookupError.OTHER_ACCOUNT,
            CardsRelayOrderLookupError.of(cardsRelay(404, ""), isSignedIn = true)
        )
    }

    @Test
    fun otherFailures_areNotMapped() {
        assertNull(CardsRelayOrderLookupError.of(cardsRelay(400, """{"code":"VALIDATION_ERROR"}"""), true))
        assertNull(CardsRelayOrderLookupError.of(IOException("timeout"), true))
        val ctx = CTXSpendException("CTX error", ServiceName.CTXSpend, 503, "")
        assertNull(CardsRelayOrderLookupError.of(ctx, true))
    }
}
