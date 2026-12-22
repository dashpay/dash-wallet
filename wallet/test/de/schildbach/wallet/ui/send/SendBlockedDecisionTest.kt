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
package de.schildbach.wallet.ui.send

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [isSendBlocked], the enter-amount screen's Send decision. The testnet report: a contact send
 * (balance behind the PIN) whose amount plus fee exceeded the balance left Send disabled with
 * no message — the shortfall was hidden until the PIN, yet still disabled Send.
 */
class SendBlockedDecisionTest {

    private fun blocked(
        errorShown: Boolean = false,
        paymentPlausible: Boolean = true,
        dryRunConfirmable: Boolean = true,
        shortfallHiddenBehindPin: Boolean = false,
        replaying: Boolean = false
    ) = isSendBlocked(errorShown, paymentPlausible, dryRunConfirmable, shortfallHiddenBehindPin, replaying)

    @Test
    fun aCheckedPayment_isNotBlocked() {
        assertFalse(blocked())
    }

    @Test
    fun aShortfallHiddenBehindThePin_doesNotDisableSend_soItsTapAsksForThePin() {
        assertFalse(blocked(dryRunConfirmable = false, shortfallHiddenBehindPin = true))
    }

    @Test
    fun aShownShortfall_blocks() {
        assertTrue(blocked(errorShown = true, dryRunConfirmable = false))
    }

    @Test
    fun aDryRunNotDoneYet_blocks() {
        assertTrue(blocked(dryRunConfirmable = false))
    }

    @Test
    fun aHiddenShortfall_stillBlocks_whenThePaymentIsNotPlausible_orTheChainReplays() {
        assertTrue(blocked(dryRunConfirmable = false, shortfallHiddenBehindPin = true, paymentPlausible = false))
        assertTrue(blocked(dryRunConfirmable = false, shortfallHiddenBehindPin = true, replaying = true))
    }
}
