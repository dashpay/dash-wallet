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

import androidx.annotation.WorkerThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Coin
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.data.WalletUIConfig
import org.slf4j.LoggerFactory

/**
 * The balance the inactivity reminder shows: the last-known Core balance the home header
 * shows before the live balance arrives ([WalletUIConfig.LAST_TOTAL_BALANCE]), not the
 * dashj wallet's own. After the cutover to the SDK the dashj wallet's balance is frozen.
 */
object InactivityReminderBalance {
    private val log = LoggerFactory.getLogger(InactivityReminderBalance::class.java)

    /**
     * What the reminder shows. [hideAmount]: Autohide Balance is on, so the amount stays
     * out of the text, which reaches notification listeners and the lock screen.
     */
    data class Reminder(val balance: Coin, val hideAmount: Boolean)

    /** Null (no reminder) when nothing is stored or it is zero. */
    @JvmStatic
    fun decide(storedDuffs: Long?, autohide: Boolean?): Reminder? =
        storedDuffs?.let(Coin::valueOf)?.takeIf { it.isPositive }?.let { Reminder(it, autohide ?: false) }

    /**
     * [decide] for the stored balance and Autohide, from one read of the store: a Reset
     * Wallet clearing it cannot pair the old balance with the cleared (absent, so off)
     * setting. An unreadable store means no reminder, and so does a stored balance that could
     * not be removed when another wallet was installed ([forgetStoredBalance]).
     */
    @WorkerThread
    @JvmStatic
    fun read(walletUIConfig: WalletUIConfig, config: Configuration): Reminder? {
        if (config.isStoredBalanceUntrusted) {
            log.info("the stored balance may be the previous wallet's, not showing the inactivity reminder")
            return null
        }
        return try {
            val stored = runBlocking { walletUIConfig.snapshotPreservingErrors() }
            decide(stored[WalletUIConfig.LAST_TOTAL_BALANCE], stored[WalletUIConfig.AUTO_HIDE_BALANCE])
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("cannot read the stored balance, not showing the inactivity reminder", e)
            null
        }
    }

    /**
     * Removes the stored balance before a created or restored wallet is installed: it is the
     * previous wallet's, and the new wallet stores its own once it syncs. Blocks, so the caller
     * publishes the new wallet only after the removal. The install goes on if the removal fails:
     * the old value is then marked untrusted in [Configuration] (another file), which keeps the
     * reminder off until the SDK stores the new wallet's balance and clears the mark.
     */
    @WorkerThread
    @JvmStatic
    fun forgetStoredBalance(walletUIConfig: WalletUIConfig, config: Configuration) {
        try {
            runBlocking { walletUIConfig.remove(WalletUIConfig.LAST_TOTAL_BALANCE) }
            config.clearStoredBalanceUntrusted()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("could not remove the previous wallet's stored balance; marking it untrusted", e)
            if (!config.markStoredBalanceUntrusted()) {
                log.error("could not mark the previous wallet's stored balance untrusted either")
            }
        }
    }
}
