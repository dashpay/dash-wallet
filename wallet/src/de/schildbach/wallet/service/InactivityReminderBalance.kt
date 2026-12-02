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
import org.dash.wallet.common.data.WalletUIConfig
import org.slf4j.LoggerFactory

/**
 * The balance the inactivity reminder shows: the last-known Core balance the home header
 * shows before the live balance arrives ([WalletUIConfig.LAST_TOTAL_BALANCE]), not the
 * dashj wallet's own. After the cutover to the SDK the dashj wallet's balance is frozen.
 */
object InactivityReminderBalance {
    private val log = LoggerFactory.getLogger(InactivityReminderBalance::class.java)

    /** The amount to remind about: null (no reminder) when nothing is stored or it is zero. */
    @JvmStatic
    fun toRemind(storedDuffs: Long?): Coin? = storedDuffs?.let(Coin::valueOf)?.takeIf { it.isPositive }

    /** [toRemind] for the stored balance. An unreadable store reads as nothing stored. */
    @WorkerThread
    @JvmStatic
    fun read(walletUIConfig: WalletUIConfig): Coin? =
        toRemind(runBlocking { walletUIConfig.get(WalletUIConfig.LAST_TOTAL_BALANCE) })

    /**
     * Whether the amount stays out of the notification text: Autohide Balance is on, or it
     * cannot be read. The text reaches notification listeners and the lock screen.
     */
    @WorkerThread
    @JvmStatic
    fun hideAmount(walletUIConfig: WalletUIConfig): Boolean = try {
        runBlocking { walletUIConfig.getPreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } ?: false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("cannot read the autohide balance setting, hiding the amount", e)
        true
    }
}
