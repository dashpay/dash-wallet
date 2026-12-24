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
package de.schildbach.wallet.database.entity

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InvitationToStringTest {
    @Test
    fun toString_neverPrintsTheInviteLinks() {
        val invitation = Invitation(
            fundingAddress = "yFundingAddress",
            userId = "userId",
            createdAt = 1L,
            shortDynamicLink = "https://dashpay.onelink.me/short-secret",
            dynamicLink = "dashpay://invite?du=bob&osk=secret-key-hex"
        )

        val text = invitation.toString()

        assertFalse(text, text.contains("short-secret"))
        assertFalse(text, text.contains("secret-key-hex"))
        assertTrue(text, text.contains("fundingAddress=yFundingAddress"))
        assertTrue(text, text.contains("hasLink=true"))
    }
}
