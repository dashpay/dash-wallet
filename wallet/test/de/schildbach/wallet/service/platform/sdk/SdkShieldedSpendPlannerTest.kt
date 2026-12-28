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
        coEvery { service.planShieldedSpend(any(), any(), any(), any()) } returns
            plan?.let { PlannedShieldedSpend(FIXTURE_WALLET_ID_HEX, account, it) }
    }

    private fun refuses(error: Throwable) {
        coEvery { service.planShieldedSpend(any(), any(), any(), any()) } throws error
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
            service.planShieldedSpend(ShieldedPaySource.IDENTITY_SHIELDED, SdkShieldedSpendAmount.Exact(50_000))
        }
    }

    @Test
    fun `Max is planned as the SDK's sweep`() = runBlocking {
        answers(sdkTransferPlan(feeCredits = 3_000, recipientCredits = 97_000))

        val plan = planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll)

        assertEquals(97_000L, (plan as ShieldedSpendPlan.Planned).recipientCredits)
        coVerify { service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkShieldedSpendAmount.SweepAll) }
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
    fun `too many notes is its own answer for an amount, by its type alone, and a failure for Max`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        refuses(DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes("any text"))
        for (kind in listOf(ShieldedSpendKind.Transfer, ShieldedSpendKind.Withdrawal)) {
            assertEquals(
                "$kind",
                ShieldedSpendPlan.TooManyNotes,
                planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(10), kind)
            )
            assertEquals(
                "$kind",
                ShieldedSpendPlan.Failed,
                planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll, kind)
            )
        }
    }

    @Test
    fun `every other refusal is a failure, never a fee or a shortfall`() = runBlocking {
        listOf(
            // The text of a too-many-notes refusal without its type decides nothing.
            DashSdkError.PlatformWallet.WalletOperation("ShieldedSpendTooManyNotes: too many notes"),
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
        coEvery { service.planShieldedSpend(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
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

    // ── the internal transfer's kinds (exact fees out of a shielded balance) ─────────────────

    /** Answers each plan as the SDK would at protocol 14: a withdrawal's Core fee comes out of its amount. */
    private fun plansEverything(feeCredits: Long, sweepCredits: Long, takesCoreFee: Boolean = true) {
        coEvery { service.planShieldedSpend(any(), any(), any(), any()) } coAnswers {
            val kind = thirdArg<ShieldedSpendKind>()
            val gross = when (val asked = secondArg<SdkShieldedSpendAmount>()) {
                is SdkShieldedSpendAmount.Exact -> asked.credits
                SdkShieldedSpendAmount.SweepAll -> sweepCredits
            }
            val withdrawal = kind == ShieldedSpendKind.Withdrawal
            PlannedShieldedSpend(
                FIXTURE_WALLET_ID_HEX,
                0,
                sdkTransferPlan(
                    feeCredits = feeCredits,
                    recipientCredits = gross - if (withdrawal && takesCoreFee) withdrawalCoreFeeCredits() else 0L,
                    totalDebitedCredits = gross + feeCredits,
                    kind = kind,
                    amount = gross,
                    coreFeePerByte = arg<Int?>(3) ?: 0
                )
            )
        }
    }

    @Test
    fun `an unshield and an identity top-up are planned as their own kind, exactly and as Max`() = runBlocking {
        plansEverything(feeCredits = 2_000, sweepCredits = 97_000)
        for (kind in listOf(ShieldedSpendKind.Unshield, ShieldedSpendKind.IdentityTopUp)) {
            val exact = planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(50_000), kind)
            exact as ShieldedSpendPlan.Planned
            assertEquals(kind, exact.sdkPlan.kind)
            assertEquals(50_000L, exact.recipientCredits)
            assertEquals(2_000L, exact.costCredits)
            val max = planner.plan(ShieldedPaySource.IDENTITY_SHIELDED, ShieldedSpendAmount.SweepAll, kind)
            assertEquals(97_000L, (max as ShieldedSpendPlan.Planned).recipientCredits)
            coVerify(exactly = 1) {
                service.planShieldedSpend(ShieldedPaySource.SHIELDED, SdkShieldedSpendAmount.Exact(50_000), kind, null)
                service.planShieldedSpend(
                    ShieldedPaySource.IDENTITY_SHIELDED,
                    SdkShieldedSpendAmount.SweepAll,
                    kind,
                    null
                )
            }
        }
    }

    @Test
    fun `a withdrawal is planned so the recipient gets exactly the amount, the Core fee on top`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        val coreFee = withdrawalCoreFeeCredits()
        plansEverything(feeCredits = 2_000, sweepCredits = 100_000_000)

        val exact = planner.plan(
            ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(5_000_000), ShieldedSpendKind.Withdrawal
        ) as ShieldedSpendPlan.Planned

        assertEquals(5_000_000L, exact.recipientCredits)
        assertEquals(5_000_000L + coreFee, exact.sdkPlan.amount)
        assertEquals(2_000L, exact.feeCredits)
        // What the user pays on top: the pool fee and the Core fee.
        assertEquals(2_000L + coreFee, exact.costCredits)
        assertEquals(5_000_000L + coreFee + 2_000L, exact.totalDebitedCredits)

        val max = planner.plan(
            ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll, ShieldedSpendKind.Withdrawal
        ) as ShieldedSpendPlan.Planned
        assertEquals(100_000_000L - coreFee, max.recipientCredits)
        coVerify(exactly = 1) {
            service.planShieldedSpend(
                ShieldedPaySource.SHIELDED,
                SdkShieldedSpendAmount.SweepAll,
                ShieldedSpendKind.Withdrawal,
                WithdrawalCoreFeeRate.duffsPerByte()
            )
        }
    }

    @Test
    fun `without a Core fee in the protocol it is planned again, for exactly the amount`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        plansEverything(feeCredits = 2_000, sweepCredits = 0, takesCoreFee = false)
        val plan = planner.plan(
            ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(5_000_000), ShieldedSpendKind.Withdrawal
        ) as ShieldedSpendPlan.Planned
        assertEquals(5_000_000L, plan.recipientCredits)
        assertEquals(5_000_000L, plan.sdkPlan.amount)
        assertEquals(2_000L, plan.costCredits)
    }

    /** As [plansEverything], but only what [balanceCredits] covers, as the SDK plans. */
    private fun plansWhatItCanPay(balanceCredits: Long, takesCoreFee: Boolean) {
        coEvery { service.planShieldedSpend(any(), any(), any(), any()) } coAnswers {
            val gross = secondArg<SdkShieldedSpendAmount.Exact>().credits
            val coreFee = if (takesCoreFee) withdrawalCoreFeeCredits() else 0L
            if (gross + 2_000 > balanceCredits) {
                throw DashSdkError.PlatformWallet.WalletOperation(
                    "Insufficient shielded balance: available $balanceCredits, required ${gross + 2_000}"
                )
            }
            if (gross <= coreFee) throw DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange("out of range")
            PlannedShieldedSpend(
                FIXTURE_WALLET_ID_HEX,
                0,
                sdkTransferPlan(
                    feeCredits = 2_000, recipientCredits = gross - coreFee, totalDebitedCredits = gross + 2_000,
                    kind = ShieldedSpendKind.Withdrawal, amount = gross, coreFeePerByte = arg<Int?>(3) ?: 0
                )
            )
        }
    }

    private suspend fun planWithdrawal(credits: Long) =
        planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(credits), ShieldedSpendKind.Withdrawal)

    @Test
    fun `without a Core fee, a balance that only covers the amount and the pool fee is enough`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        plansWhatItCanPay(balanceCredits = 5_002_000, takesCoreFee = false)
        val plan = planWithdrawal(5_000_000) as ShieldedSpendPlan.Planned
        assertEquals(5_000_000L, plan.recipientCredits)
        assertEquals(5_002_000L, plan.totalDebitedCredits)
        // One credit more is a real shortfall.
        assertEquals(ShieldedSpendPlan.InsufficientFunds, planWithdrawal(5_000_001))
        // With room for the fee on top, still planned for exactly the amount.
        plansWhatItCanPay(balanceCredits = 5_002_000 + withdrawalCoreFeeCredits(), takesCoreFee = false)
        assertEquals(5_000_000L, (planWithdrawal(5_000_000) as ShieldedSpendPlan.Planned).totalDebitedCredits - 2_000)
    }

    @Test
    fun `with a Core fee, a balance that does not cover it is insufficient, never a smaller payment`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        val coreFee = withdrawalCoreFeeCredits()
        val amount = coreFee * 2
        for (balance in listOf(amount + 2_000, amount + coreFee + 1_999)) {
            plansWhatItCanPay(balance, takesCoreFee = true)
            assertEquals("$balance", ShieldedSpendPlan.InsufficientFunds, planWithdrawal(amount))
        }
        // The amount alone is refused for another reason: the shortfall is still the answer.
        plansWhatItCanPay(balanceCredits = coreFee + 2_000, takesCoreFee = true)
        assertEquals(ShieldedSpendPlan.InsufficientFunds, planWithdrawal(coreFee))
        plansWhatItCanPay(amount + coreFee + 2_000, takesCoreFee = true)
        assertEquals(amount, (planWithdrawal(amount) as ShieldedSpendPlan.Planned).recipientCredits)
    }

    @Test
    fun `a withdrawal refused for another reason is not planned a second time`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        refuses(DashSdkError.PlatformWallet.ShieldedBalanceBusy("busy"))
        assertEquals(ShieldedSpendPlan.Failed, planWithdrawal(5_000_000))
        coVerify(exactly = 1) { service.planShieldedSpend(any(), any(), any(), any()) }
    }

    @Test
    fun `a withdrawal with the Core fee rate unreadable is a failure, never planned without it`() = runBlocking {
        plansEverything(feeCredits = 2_000, sweepCredits = 100_000_000)
        WithdrawalCoreFeeRate.clearForTests()
        try {
            assertEquals(
                ShieldedSpendPlan.Failed,
                planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll, ShieldedSpendKind.Withdrawal)
            )
            coVerify(exactly = 0) { service.planShieldedSpend(any(), any(), any(), any()) }
        } finally {
            useSdkWithdrawalCoreFeeRate()
        }
    }

    @Test
    fun `a sweep below the least withdrawal is insufficient funds, a typed amount a failure`() = runBlocking {
        useSdkWithdrawalCoreFeeRate()
        refuses(DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange("out of range"))
        assertEquals(
            ShieldedSpendPlan.InsufficientFunds,
            planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.SweepAll, ShieldedSpendKind.Withdrawal)
        )
        assertEquals(
            ShieldedSpendPlan.Failed,
            planner.plan(ShieldedPaySource.SHIELDED, ShieldedSpendAmount.Exact(10), ShieldedSpendKind.Withdrawal)
        )
    }

    @Test
    fun `only a withdrawal delivers less than its amount, and only a plan of the kind asked for is used`() {
        val short = sdkTransferPlan(
            feeCredits = 2_000, recipientCredits = 40_000, totalDebitedCredits = 52_000,
            kind = ShieldedSpendKind.Withdrawal, amount = 50_000
        )
        fun planned(kind: ShieldedSpendKind, requested: ShieldedSpendAmount) =
            plannedShieldedSpendOf(short, FIXTURE_WALLET_ID_HEX, requested, kind)
        assertTrue(planned(ShieldedSpendKind.Withdrawal, ShieldedSpendAmount.SweepAll) is ShieldedSpendPlan.Planned)
        val exact = planned(ShieldedSpendKind.Withdrawal, ShieldedSpendAmount.Exact(40_000))
        assertTrue(exact is ShieldedSpendPlan.Planned)
        assertEquals(ShieldedSpendPlan.Failed, planned(ShieldedSpendKind.Withdrawal, ShieldedSpendAmount.Exact(50_000)))
        assertEquals(ShieldedSpendPlan.Failed, planned(ShieldedSpendKind.Unshield, ShieldedSpendAmount.SweepAll))
        assertEquals(ShieldedSpendPlan.Failed, planned(ShieldedSpendKind.Transfer, ShieldedSpendAmount.SweepAll))
    }
}
