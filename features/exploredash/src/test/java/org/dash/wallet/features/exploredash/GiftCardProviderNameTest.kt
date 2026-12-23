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
import org.dash.wallet.features.exploredash.ui.dashspend.dialogs.giftCardProviderName
import org.junit.Assert.assertEquals
import org.junit.Test

class GiftCardProviderNameTest {
    @Test
    fun eachProviderIsNamedInItsSupportEmailSubject() {
        assertEquals("CTX", giftCardProviderName(ServiceName.CTXSpend))
        assertEquals("PiggyCards", giftCardProviderName(ServiceName.PiggyCards))
        // An out-of-stock CardsRelay order used to be reported as "PiggyCards Issue: Out of Stock"
        assertEquals("CardsRelay", giftCardProviderName(ServiceName.CardsRelay))
    }
}
