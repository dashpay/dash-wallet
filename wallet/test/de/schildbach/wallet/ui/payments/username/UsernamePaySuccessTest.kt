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

import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.FIXTURE_WALLET_ID_HEX
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.money.Fiat
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MO-1248: the success screen of a private payment, only for the SDK's confirmed Sent. */
@OptIn(ExperimentalCoroutinesApi::class)
class UsernamePaySuccessTest {
    private val identity = ByteArray(32) { 1 }

    private fun request(displayName: String? = "Bob B", rate: Fiat? = Fiat.valueOf("USD", 3_000_000L)) =
        ShieldedTipSendRequest(
            ShieldedPaySource.IDENTITY_SHIELDED,
            "bob",
            null,
            ContactTipReview(
                FIXTURE_WALLET_ID_HEX,
                ShieldedTipReview(ShieldedTipRecipient(identity, ByteArray(43) { 2 }), ShieldedTipRecipientChange.New, false),
                ShieldedPaySource.IDENTITY_SHIELDED
            ),
            // 1_234_567 credits of fee: 1 234.567 duffs, shown rounded UP as on the confirm sheet.
            plannedForTest(feeCredits = 1_234_567, recipientCredits = 5_000_000_999),
            displayName = displayName,
            rate = rate
        )

    private fun done(result: ShieldedTipSendResult, request: ShieldedTipSendRequest = request(), at: Long = 77L) =
        UsernamePayStatus.Done(UsernamePayExecution.Finished(request, result, at), result)

    @Test
    fun theConfirmedSent_isSuccess_withTheFiguresOfThePlanAndTheConfirmSheet() {
        val success = usernamePaySuccessOf(done(ShieldedTipSendResult.Sent))
        assertEquals(
            ShieldedPaymentSuccess(
                amountDuffs = 5_000_000L, // credits floored, as the sheet showed it
                feeDuffs = 1_235L, // credits rounded up, as the sheet showed it
                source = ShieldedPaySource.IDENTITY_SHIELDED,
                username = "bob",
                displayName = "Bob B",
                recipientIdentityId = org.bitcoinj.core.Base58.encode(identity),
                rateFiatCode = "USD",
                rateFiatValue = 3_000_000L,
                completedAtMs = 77L
            ),
            success
        )
    }

    @Test
    fun withoutARateOrADisplayName_successShowsNeither() {
        val success = usernamePaySuccessOf(done(ShieldedTipSendResult.Sent, request(displayName = "bob", rate = null)))
        assertNull(success?.displayName)
        assertNull(success?.rateFiatCode)
        assertNull(success?.rateFiatValue)
    }

    @Test
    fun noOtherOutcome_isEverSuccess() {
        assertNull(usernamePaySuccessOf(done(ShieldedTipSendResult.MayHaveGoneThrough)))
        assertNull(usernamePaySuccessOf(done(ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC))))
        // A payment interrupted by a restart may have gone through: never success.
        assertNull(
            usernamePaySuccessOf(
                UsernamePayStatus.Done(UsernamePayExecution.InterruptedByRestart, ShieldedTipSendResult.MayHaveGoneThrough, true)
            )
        )
        assertNull(usernamePaySuccessOf(UsernamePayStatus.Sending(UsernamePayExecution.Sending(request()))))
        assertNull(usernamePaySuccessOf(UsernamePayStatus.Idle))
        assertNull(usernamePaySuccessOf(UsernamePayStatus.Busy))
    }

    @Test
    fun theUiState_offersSuccess_untilTheFlowIsFinished() {
        val state = UsernamePayAmountUIState(status = done(ShieldedTipSendResult.Sent))
        assertTrue(state.openSuccess != null)
        assertNull(state.copy(finished = true).openSuccess)
        assertNull(UsernamePayAmountUIState(status = done(ShieldedTipSendResult.MayHaveGoneThrough)).openSuccess)
    }

    @Test
    fun theExecutor_stampsWhenTheSdkAnswered() = runTest {
        val executor = UsernamePayExecutor(
            { ShieldedTipSendResult.Sent },
            FakeInFlightMarker(),
            TestScope(UnconfinedTestDispatcher(testScheduler)),
            clock = { 4_242L }
        )
        assertTrue(executor.submit(request()))
        val finished = executor.state.value as UsernamePayExecution.Finished
        assertEquals(4_242L, finished.finishedAtMs)
        assertEquals(4_242L, usernamePaySuccessOf(usernamePayStatusOf(finished))?.completedAtMs)
    }
}
