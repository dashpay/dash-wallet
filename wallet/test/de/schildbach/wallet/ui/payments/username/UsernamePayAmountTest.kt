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

import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.dashToCredits
import de.schildbach.wallet.service.platform.sdk.plannedForTest
import de.schildbach.wallet.ui.shielded.fiatTextToDashOrNull
import org.dash.wallet.common.money.Dash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The pure parts of the username payment's amount screen (MO-1246). */
class UsernamePayAmountTest {

    // ── To label ────────────────────────────────────────────────────────────

    @Test
    fun toLabel_showsTheUsername_withoutAt_overTheDisplayName() {
        assertEquals(RecipientLabel("bob", "Bob Lee"), recipientLabelOf("Bob Lee", "@bob"))
    }

    @Test
    fun toLabel_withoutADisplayName_showsTheUsernameOnly() {
        assertEquals(RecipientLabel("bob", null), recipientLabelOf(null, "bob"))
        assertEquals(RecipientLabel("bob", null), recipientLabelOf("   ", "bob"))
    }

    @Test
    fun toLabel_neverShowsTheUsernameTwice() {
        assertEquals(RecipientLabel("bob", null), recipientLabelOf("bob", "bob"))
        assertEquals(RecipientLabel("Bob", null), recipientLabelOf("BOB", "Bob"))
        assertEquals(RecipientLabel("bob", null), recipientLabelOf("@Bob ", "bob"))
    }

    // ── Sources and balances ────────────────────────────────────────────────

    @Test
    fun sources_bothWithAUsername_shieldedOnlyWithoutOne_orWhenUnknown() {
        val both = listOf(ShieldedPaySource.SHIELDED, ShieldedPaySource.IDENTITY_SHIELDED)
        assertEquals(both, usernamePaySources(hasUsername = true, identityAccountExists = true))
        assertEquals(listOf(ShieldedPaySource.SHIELDED), usernamePaySources(false, true))
        assertEquals(listOf(ShieldedPaySource.SHIELDED), usernamePaySources(null, true))
        assertEquals(listOf(ShieldedPaySource.SHIELDED), usernamePaySources(true, identityAccountExists = false))
    }

    @Test
    fun defaultSource_isShielded() {
        assertEquals(ShieldedPaySource.SHIELDED, DEFAULT_USERNAME_PAY_SOURCE)
    }

    @Test
    fun anUnknownBalance_isNeverZero() {
        assertEquals(SourceBalance.Unavailable, shieldedSourceBalanceOf(null))
        assertEquals(SourceBalance.Known(Dash.ZERO), shieldedSourceBalanceOf(Dash.ZERO))
        assertEquals(SourceBalance.Unavailable, identitySourceBalanceOf(IdentityShieldedBalance.Unknown))
        assertNull(identitySourceBalanceOf(IdentityShieldedBalance.None))
        assertEquals(SourceBalance.Known(Dash(5)), identitySourceBalanceOf(IdentityShieldedBalance.Known(Dash(5))))
    }

    // ── Amounts and the fee ─────────────────────────────────────────────────

    @Test
    fun credits_areExact_withEightDecimals() {
        assertEquals(12_345_678_000L, dashToCredits(Dash(12_345_678)))
        assertEquals(100_000_000_000L, dashToCredits(Dash.parse("1")))
        assertEquals(Dash(1), dashOfCredits(1_999))
        // A fee is never shown smaller than it is.
        assertEquals(Dash(2), feeDashOf(1_001))
    }

    @Test
    fun problem_feeBoundary_equalIsRefused_aboveIsAccepted() {
        val balance = SourceBalance.Known(Dash(1_000_000))
        val fee = 1_000_000L
        val atFee = plannedForTest(feeCredits = fee, recipientCredits = fee, totalDebitedCredits = 2 * fee)
        assertEquals(UsernamePayProblem.NotAboveFee(Dash(1_000)), usernamePayProblem(Dash(1_000), balance, atFee))
        val above = plannedForTest(fee, fee + 1_000, 2 * fee + 1_000)
        assertNull(usernamePayProblem(Dash(1_001), balance, above))
    }

    @Test
    fun problem_aMaxNotAboveItsFee_isABalanceTooSmall_aTypedAmountKeepsItsOwnReason() {
        val balance = SourceBalance.Known(Dash(1_000_000))
        val fee = 1_000_000L
        val atFee = plannedForTest(feeCredits = fee, recipientCredits = fee, totalDebitedCredits = 2 * fee)
        assertEquals(
            UsernamePayProblem.BalanceTooSmall(Dash(1_000)),
            usernamePayProblem(Dash(1_000), balance, atFee, isMax = true, maxPlan = atFee)
        )
        assertEquals(
            UsernamePayProblem.NotAboveFee(Dash(1_000)),
            usernamePayProblem(Dash(1_000), balance, atFee, isMax = false, maxPlan = atFee)
        )
        val above = plannedForTest(fee, fee + 1_000, 2 * fee + 1_000)
        assertNull(usernamePayProblem(Dash(1_001), balance, above, isMax = true, maxPlan = above))
    }

    @Test
    fun problem_tooManyNotes_namesThePlannedMax_andNeverAGuess() {
        val balance = SourceBalance.Known(Dash(1_000_000))
        fun problem(maxPlan: ShieldedSpendPlan?) =
            usernamePayProblem(Dash(900_000), balance, ShieldedSpendPlan.TooManyNotes, isMax = false, maxPlan = maxPlan)

        val max = plannedForTest(feeCredits = 1_000_000, recipientCredits = 600_000_999, totalDebitedCredits = 601_000_999)
        assertEquals(UsernamePayProblem.TooManyNotes(Dash(600_000)), problem(max))
        // Max not planned yet, or not known: as any failed plan.
        for (unknown in listOf(null, ShieldedSpendPlan.Unavailable, ShieldedSpendPlan.Failed, ShieldedSpendPlan.InsufficientFunds)) {
            assertEquals("$unknown", UsernamePayProblem.FeeFailed, problem(unknown))
        }
        // Not even Max can be sent: that is the reason, never "the most you can send".
        val tooSmall = plannedForTest(feeCredits = 1_000_000, recipientCredits = 1_000_000, totalDebitedCredits = 2_000_000)
        assertEquals(UsernamePayProblem.BalanceTooSmall(Dash(1_000)), problem(tooSmall))
        val overBalance = plannedForTest(1_000_000, 1_000_000_000, 1_001_000_000)
        assertEquals(UsernamePayProblem.InsufficientFunds, problem(overBalance))
    }

    @Test
    fun problem_insufficient_whenTheAmountOrTheAmountAndFeeExceedTheBalance() {
        val balance = SourceBalance.Known(Dash(10_000))
        assertEquals(UsernamePayProblem.InsufficientFunds, usernamePayProblem(Dash(10_001), balance, null))
        val overByFee = plannedForTest(5_000_000, 10_000_000, 15_000_000)
        assertEquals(UsernamePayProblem.InsufficientFunds, usernamePayProblem(Dash(10_000), balance, overByFee))
        assertEquals(
            UsernamePayProblem.InsufficientFunds,
            usernamePayProblem(Dash(10_000), balance, ShieldedSpendPlan.InsufficientFunds)
        )
    }

    @Test
    fun problem_aSweepOfSubDuffCredits_isNotRefused_forCreditsTheBalanceRenderingDropped() {
        // 100,000,001 spendable credits read as 100,000 duffs: a sweep debits all of them.
        val shown = SourceBalance.Known(Dash(100_000))
        val sweep = plannedForTest(
            feeCredits = 1_000_000,
            recipientCredits = 99_000_001,
            totalDebitedCredits = 100_000_001
        )
        assertNull(usernamePayProblem(Dash(99_000), shown, sweep))
        val mostItCanHold = plannedForTest(1_000_000, 99_000_999, 100_000_999)
        assertNull(usernamePayProblem(Dash(99_000), shown, mostItCanHold))
        val more = plannedForTest(1_000_000, 99_001_000, 100_001_000)
        assertEquals(UsernamePayProblem.InsufficientFunds, usernamePayProblem(Dash(99_001), shown, more))
        assertEquals(100_000_999L, maxCreditsOf(Dash(100_000)))
        assertEquals(Long.MAX_VALUE, maxCreditsOf(Dash(Long.MAX_VALUE / 1_000)))
    }

    @Test
    fun problem_unknownStatesAreNeverAFee() {
        val balance = SourceBalance.Known(Dash(10_000))
        assertEquals(UsernamePayProblem.FeeUnavailable, usernamePayProblem(Dash(1), balance, ShieldedSpendPlan.Unavailable))
        assertEquals(UsernamePayProblem.FeeFailed, usernamePayProblem(Dash(1), balance, ShieldedSpendPlan.Failed))
        assertEquals(UsernamePayProblem.BalanceUnavailable, usernamePayProblem(Dash(1), SourceBalance.Unavailable, null))
        assertNull(usernamePayProblem(Dash(1), SourceBalance.Loading, null))
        assertNull(usernamePayProblem(Dash.ZERO, balance, null))
    }

    @Test
    fun fiat_thatNoLongHolds_convertsToNothing() {
        val rate = org.dash.wallet.common.money.Fiat.valueOf("USD", 30L * 100_000_000)
        assertEquals(Dash(100_000_000), fiatTextToDashOrNull("30", "USD", rate))
        assertNull(fiatTextToDashOrNull("10000000000000", "USD", rate)) // too many duffs
        assertNull(fiatTextToDashOrNull("1000000000000000000000", "USD", rate)) // too many fiat units
        assertNull(fiatTextToDashOrNull("30", "USD", null))
    }

    @Test
    fun recipient_fromArgs_needsAUsernameAndAnIdentity() {
        val args = mapOf(
            ShieldedPayRecipient.ARG_USERNAME to "bob",
            ShieldedPayRecipient.ARG_IDENTITY_ID to "id",
            ShieldedPayRecipient.ARG_DISPLAY_NAME to "Bob Lee"
        )
        assertEquals(ShieldedPayRecipient("bob", "id", "Bob Lee", null), ShieldedPayRecipient.fromArgs(args::get))
        assertNull(ShieldedPayRecipient.fromArgs(mapOf(ShieldedPayRecipient.ARG_USERNAME to "bob")::get))
        assertNull(ShieldedPayRecipient.fromArgs(mapOf(ShieldedPayRecipient.ARG_IDENTITY_ID to "id")::get))
        assertEquals("ShieldedPayRecipient(<redacted>)", ShieldedPayRecipient("bob", "id", null, null).toString())
    }
}
