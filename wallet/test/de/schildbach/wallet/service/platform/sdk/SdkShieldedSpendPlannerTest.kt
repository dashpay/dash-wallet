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

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.dashfoundation.dashsdk.wallet.ShieldedSpendAmount as SdkShieldedSpendAmount

/** The SDK planner's mapping: amounts in, the SDK plan out, refusals to answers that are never a fee. */
class SdkShieldedSpendPlannerTest {

    private val service = mockk<ShieldedBalanceService>()
    private val planner = SdkShieldedSpendPlanner(service, timeoutMs = 2_000)

    private fun answers(plan: org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan?, account: Int = 0) {
        coEvery { service.planShieldedTransfer(any(), any()) } returns
            plan?.let { PlannedShieldedTransfer(FIXTURE_WALLET_ID_HEX, account, it) }
    }

    private fun refuses(error: Throwable) {
        coEvery { service.planShieldedTransfer(any(), any()) } throws error
    }

    @Test
    fun `an exact amount is planned as exactly it, and the plan is the SDK's own`() = runBlocking {
        val sdkPlan = sdkTransferPlan(feeCredits = 2_000, recipientCredits = 50_000)
        answers(sdkPlan)

        val plan = planner.plan(ShieldedPaySource.IDENTITY_SHIELDED, ShieldedSpendAmount.Exact(50_000))

        assertTrue(plan is ShieldedSpendPlan.Planned)
        plan as ShieldedSpendPlan.Planned
        assertSame(sdkPlan, plan.sdkPlan)
        assertEquals(FIXTURE_WALLET_ID_HEX, plan.walletIdHex)
        assertEquals(2_000L, plan.feeCredits)
        assertEquals(50_000L, plan.recipientCredits)
        assertEquals(52_000L, plan.totalDebitedCredits)
        assertEquals("Planned(<redacted>)", plan.toString())
        coVerify {
            service.planShieldedTransfer(ShieldedPaySource.IDENTITY_SHIELDED, SdkShieldedSpendAmount.Exact(50_000))
        }
    }

    @Test
    fun `Max is planned as the SDK's sweep`() = runBlocking {
        answers(sdkTransferPlan(feeCredits = 3_000, recipientCredits = 97_000))

        val plan = planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll)

        assertEquals(97_000L, (plan as ShieldedSpendPlan.Planned).recipientCredits)
        coVerify { service.planShieldedTransfer(ShieldedPaySource.SHIELDED, SdkShieldedSpendAmount.SweepAll) }
    }

    @Test
    fun `nothing to plan from is unavailable`() = runBlocking {
        answers(null)
        assertEquals(ShieldedSpendPlan.Unavailable, planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll))
    }

    @Test
    fun `a shortfall of the source's notes is insufficient funds`() = runBlocking {
        listOf(
            DashSdkError.PlatformWallet.WalletOperation("Insufficient shielded balance: available 1, required 2"),
            DashSdkError.PlatformWallet.WalletOperation("No unspent shielded notes available")
        ).forEach { error ->
            refuses(error)
            assertEquals(
                ShieldedSpendPlan.InsufficientFunds,
                planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(10))
            )
        }
    }

    @Test
    fun `every other refusal is a failure, never a fee or a shortfall`() = runBlocking {
        listOf(
            DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes("too many notes"),
            DashSdkError.PlatformWallet.WalletOperation("shielded account 3 not bound"),
            DashSdkError.PlatformWallet.ShieldedBalanceBusy("busy"),
            // Not the SDK's refusal: its text decides nothing.
            IllegalStateException("Insufficient shielded balance")
        ).forEach { error ->
            refuses(error)
            assertEquals(
                error.javaClass.simpleName,
                ShieldedSpendPlan.Failed,
                planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(10))
            )
        }
        refuses(UnsatisfiedLinkError("no libdash_sdk"))
        assertEquals(ShieldedSpendPlan.Failed, planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(10)))
    }

    @Test
    fun `a plan that does not finish in time is a failure`() = runBlocking {
        coEvery { service.planShieldedTransfer(any(), any()) } coAnswers { awaitCancellation() }
        val quick = SdkShieldedSpendPlanner(service, timeoutMs = 50)
        assertEquals(ShieldedSpendPlan.Failed, quick.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll))
    }

    @Test
    fun `a plan that is not the one asked for, or does not add up, is a failure`() {
        val exact = ShieldedSpendAmount.Exact(50_000)
        listOf(
            sdkTransferPlan(feeCredits = 2_000, recipientCredits = 49_000) to exact,
            sdkTransferPlan(feeCredits = 2_000, recipientCredits = 50_000, kind = ShieldedSpendKind.Unshield) to exact,
            sdkTransferPlan(feeCredits = 2_000, recipientCredits = 50_000, totalDebitedCredits = 51_000) to exact,
            sdkTransferPlan(feeCredits = -1, recipientCredits = 50_000) to exact,
            sdkTransferPlan(feeCredits = 2_000, recipientCredits = 40_000, amount = 50_000) to exact,
            sdkTransferPlan(feeCredits = 0, recipientCredits = 0) to ShieldedSpendAmount.SweepAll,
            // Notes that do not cover the debit prove nothing.
            sdkTransferPlan(feeCredits = 2_000, recipientCredits = 50_000, totalInput = 51_999) to exact,
            sdkTransferPlan(feeCredits = 2_000, recipientCredits = 50_000, noteCount = 0) to exact,
            sdkTransferPlan(feeCredits = 2, recipientCredits = Long.MAX_VALUE, totalDebitedCredits = 1) to
                ShieldedSpendAmount.SweepAll
        ).forEach { (sdkPlan, requested) ->
            assertEquals(
                sdkPlan.toString(),
                ShieldedSpendPlan.Failed,
                plannedShieldedSpendOf(sdkPlan, FIXTURE_WALLET_ID_HEX, requested)
            )
        }
        assertTrue(
            plannedShieldedSpendOf(sdkTransferPlan(0, 50_000), FIXTURE_WALLET_ID_HEX, exact) is ShieldedSpendPlan.Planned
        )
    }
}
