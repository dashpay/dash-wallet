/*
 * Copyright (c) 2026. Dash Core Group.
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

import org.dash.wallet.features.exploredash.data.dashspend.model.GiftCardStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class GiftCardStatusTest {
    /** CTXSpendRepository maps a gift card's status with valueOf(status.uppercase()), which throws on a miss. */
    @Test
    fun everyStatusCtxSendsHasAValue() {
        val expected = mapOf(
            "unpaid" to GiftCardStatus.UNPAID,
            "paid" to GiftCardStatus.PAID,
            "fulfilled" to GiftCardStatus.FULFILLED,
            "rejected" to GiftCardStatus.REJECTED,
            "expired" to GiftCardStatus.EXPIRED
        )

        expected.forEach { (status, value) ->
            assertEquals(status, value, GiftCardStatus.valueOf(status.uppercase()))
        }
    }
}
