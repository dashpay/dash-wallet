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

package de.schildbach.wallet.ui.payments.username

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class SendToUsernameRowTapTest {
    private fun row(sent: Boolean, received: Boolean) = UsernameRow(
        UsernameSearchResult(
            "bob",
            DashPayProfile("bob-id", "bob"),
            if (sent) mockk<DashPayContactRequest>(relaxed = true) else null,
            if (received) mockk<DashPayContactRequest>(relaxed = true) else null
        )
    )

    @Test
    fun withThePayChoiceOn_everyRowOpensIt_contactOrNot() {
        for (sent in listOf(false, true)) {
            for (received in listOf(false, true)) {
                assertEquals(UsernameRowTap.PAY_CHOICE, usernameRowTap(payChoiceEnabled = true, row(sent, received)))
            }
        }
    }

    @Test
    fun withThePayChoiceOff_aContactWhoseRequestWeHold_isPaidOnCore() {
        assertEquals(UsernameRowTap.CORE, usernameRowTap(payChoiceEnabled = false, row(sent = true, received = true)))
        assertEquals(UsernameRowTap.CORE, usernameRowTap(payChoiceEnabled = false, row(sent = false, received = true)))
    }

    @Test
    fun withThePayChoiceOff_anyoneElse_getsTheirProfile() {
        assertEquals(UsernameRowTap.PROFILE, usernameRowTap(payChoiceEnabled = false, row(sent = false, received = false)))
        assertEquals(UsernameRowTap.PROFILE, usernameRowTap(payChoiceEnabled = false, row(sent = true, received = false)))
    }
}
