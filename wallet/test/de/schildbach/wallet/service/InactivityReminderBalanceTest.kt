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
package de.schildbach.wallet.service

import io.mockk.coEvery
import io.mockk.mockk
import org.bitcoinj.core.Coin
import org.dash.wallet.common.data.WalletUIConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class InactivityReminderBalanceTest {
    private val walletUIConfig = mockk<WalletUIConfig>()

    @Test
    fun `reminds about the stored balance`() {
        coEvery { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) } returns 150_000_000L

        assertEquals(Coin.valueOf(150_000_000L), InactivityReminderBalance.read(walletUIConfig))
    }

    @Test
    fun `no reminder when nothing is stored or the stored balance is zero`() {
        assertNull(InactivityReminderBalance.toRemind(null))
        assertNull(InactivityReminderBalance.toRemind(0L))
    }

    @Test
    fun `the amount is shown only when autohide is off`() {
        coEvery { walletUIConfig.getPreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns false
        assertFalse(InactivityReminderBalance.hideAmount(walletUIConfig))

        coEvery { walletUIConfig.getPreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns null
        assertFalse("never set", InactivityReminderBalance.hideAmount(walletUIConfig))

        coEvery { walletUIConfig.getPreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns true
        assertTrue(InactivityReminderBalance.hideAmount(walletUIConfig))
    }

    @Test
    fun `an unreadable autohide setting hides the amount`() {
        coEvery {
            walletUIConfig.getPreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE)
        } throws IOException("unreadable")

        assertTrue(InactivityReminderBalance.hideAmount(walletUIConfig))
    }
}
