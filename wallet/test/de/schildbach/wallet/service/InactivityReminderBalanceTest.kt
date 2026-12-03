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

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import de.schildbach.wallet.service.InactivityReminderBalance.Reminder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import org.bitcoinj.core.Coin
import org.dash.wallet.common.data.WalletUIConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class InactivityReminderBalanceTest {
    private val balance = Coin.valueOf(150_000_000L)
    private val walletUIConfig = mockk<WalletUIConfig>(relaxed = true)

    @Test
    fun `reminds about the stored balance, with the amount while autohide is off`() {
        assertEquals(Reminder(balance, hideAmount = false), InactivityReminderBalance.decide(balance.value, false))
        assertEquals("never set", Reminder(balance, hideAmount = false), InactivityReminderBalance.decide(balance.value, null))
    }

    @Test
    fun `autohide leaves the amount out`() {
        assertEquals(Reminder(balance, hideAmount = true), InactivityReminderBalance.decide(balance.value, true))
    }

    @Test
    fun `no reminder when nothing is stored or the stored balance is zero`() {
        assertNull(InactivityReminderBalance.decide(null, false))
        assertNull(InactivityReminderBalance.decide(0L, false))
    }

    @Test
    fun `the balance and autohide come from one read`() {
        coEvery { walletUIConfig.snapshotPreservingErrors() } returns preferencesOf(
            WalletUIConfig.LAST_TOTAL_BALANCE to balance.value,
            WalletUIConfig.AUTO_HIDE_BALANCE to true
        )

        assertEquals(Reminder(balance, hideAmount = true), InactivityReminderBalance.read(walletUIConfig))
        coVerify(exactly = 1) { walletUIConfig.snapshotPreservingErrors() }
    }

    /** Reset Wallet cleared the store: the balance is gone with the setting, so nothing to show. */
    @Test
    fun `a cleared store means no reminder`() {
        coEvery { walletUIConfig.snapshotPreservingErrors() } returns emptyPreferences()

        assertNull(InactivityReminderBalance.read(walletUIConfig))
    }

    @Test
    fun `an unreadable store means no reminder`() {
        coEvery { walletUIConfig.snapshotPreservingErrors() } throws IOException("unreadable")

        assertNull(InactivityReminderBalance.read(walletUIConfig))
    }

    @Test
    fun `installing a wallet removes the previous wallet's stored balance before returning`() {
        InactivityReminderBalance.forgetStoredBalance(walletUIConfig)

        coVerify(exactly = 1) { walletUIConfig.remove(WalletUIConfig.LAST_TOTAL_BALANCE) }
    }

    @Test
    fun `a failed removal does not stop the install`() {
        coEvery { walletUIConfig.remove(WalletUIConfig.LAST_TOTAL_BALANCE) } throws IOException("unwritable")

        InactivityReminderBalance.forgetStoredBalance(walletUIConfig)
    }
}
