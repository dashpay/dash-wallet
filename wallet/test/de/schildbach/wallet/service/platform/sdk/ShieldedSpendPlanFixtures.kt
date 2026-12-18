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

import org.dashfoundation.dashsdk.wallet.ShieldedSpendKind
import org.dashfoundation.dashsdk.wallet.ShieldedSpendPlan as SdkShieldedSpendPlan

/** The wallet id the fixtures plan on. */
internal val FIXTURE_WALLET_ID_HEX = "ab".repeat(32)

/** An SDK transfer plan sending [recipientCredits] for [feeCredits], debiting [totalDebitedCredits]. */
internal fun sdkTransferPlan(
    feeCredits: Long,
    recipientCredits: Long,
    totalDebitedCredits: Long = recipientCredits + feeCredits,
    kind: ShieldedSpendKind = ShieldedSpendKind.Transfer,
    amount: Long = recipientCredits,
    totalInput: Long = totalDebitedCredits,
    noteCount: Int = 1
): SdkShieldedSpendPlan = SdkShieldedSpendPlan(
    kind = kind,
    coreFeePerByte = 0,
    amount = amount,
    recipientAmount = recipientCredits,
    fee = feeCredits,
    totalInput = totalInput,
    totalDebited = totalDebitedCredits,
    noteCount = noteCount,
    digest = ByteArray(32) { 7 }
)

/** A [ShieldedSpendPlan.Planned] with these figures, as the SDK would plan it. */
internal fun plannedForTest(
    feeCredits: Long,
    recipientCredits: Long,
    totalDebitedCredits: Long = recipientCredits + feeCredits
): ShieldedSpendPlan.Planned =
    ShieldedSpendPlan.Planned(sdkTransferPlan(feeCredits, recipientCredits, totalDebitedCredits), FIXTURE_WALLET_ID_HEX)
