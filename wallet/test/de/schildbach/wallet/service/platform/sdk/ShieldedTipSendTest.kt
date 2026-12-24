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

package de.schildbach.wallet.service.platform.sdk

import org.dashfoundation.dashsdk.errors.DashSdkError
import org.junit.Assert.assertEquals
import org.junit.Test

class ShieldedTipSendTest {
    private fun notSent(reason: ShieldedTipNotSentReason) = ShieldedTipSendResult.NotSent(reason)

    @Test
    fun eachTypedRefusal_isNotSent_withItsReason() {
        assertEquals(
            notSent(ShieldedTipNotSentReason.PLAN_CHANGED),
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedPlanChanged("x"))
        )
        assertEquals(
            notSent(ShieldedTipNotSentReason.PENDING),
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedTipPending("x"))
        )
        assertEquals(
            notSent(ShieldedTipNotSentReason.NAME_NOT_FOUND),
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedTipNameNotFound("x"))
        )
        assertEquals(
            notSent(ShieldedTipNotSentReason.NO_SHIELDED_ADDRESS),
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedTipNoShieldedAddress("x"))
        )
        assertEquals(
            notSent(ShieldedTipNotSentReason.RECIPIENT_MOVED),
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch("x"))
        )
        assertEquals(
            notSent(ShieldedTipNotSentReason.RECIPIENT_CHANGED),
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedTipRecipientChanged("x"))
        )
    }

    @Test
    fun anUnconfirmedSubmission_mayHaveGoneThrough_evenWrappedOrWithARefusalsWording() {
        assertEquals(
            ShieldedTipSendResult.MayHaveGoneThrough,
            shieldedTipSendResultOf(DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed("Insufficient funds"))
        )
        assertEquals(
            ShieldedTipSendResult.MayHaveGoneThrough,
            shieldedTipSendResultOf(DashSdkError.StateTransitionResultUnconfirmed("x"))
        )
        assertEquals(
            ShieldedTipSendResult.MayHaveGoneThrough,
            shieldedTipSendResultOf(
                RuntimeException("wrapped", DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed("x"))
            )
        )
    }

    @Test
    fun anyOtherSdkError_sentNothing_butAnUnknownError_mayHaveGoneThrough() {
        assertEquals(
            notSent(ShieldedTipNotSentReason.GENERIC),
            shieldedTipSendResultOf(DashSdkError.NotFound("no identity"))
        )
        assertEquals(ShieldedTipSendResult.MayHaveGoneThrough, shieldedTipSendResultOf(IllegalStateException("?")))
    }
}
