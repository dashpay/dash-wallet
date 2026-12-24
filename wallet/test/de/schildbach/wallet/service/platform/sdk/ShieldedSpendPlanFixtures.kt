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
    noteCount: Int = 1,
    coreFeePerByte: Int = 0
): SdkShieldedSpendPlan = SdkShieldedSpendPlan(
    kind = kind,
    coreFeePerByte = coreFeePerByte,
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

/**
 * The plan of an internal transfer into the own [to] balance delivering [recipientCredits], as the
 * SDK would make it: to Core the gross amount carries the asset unlock's Core fee, which comes out
 * of it ([useSdkWithdrawalCoreFeeRate] first).
 */
internal fun plannedMoveForTest(
    to: SendBalance,
    recipientCredits: Long,
    feeCredits: Long = 1_000_000L,
    walletIdHex: String = FIXTURE_WALLET_ID_HEX
): ShieldedSpendPlan.Planned {
    val toCore = to == SendBalance.CORE
    val gross = recipientCredits + if (toCore) withdrawalCoreFeeCredits() else 0L
    return ShieldedSpendPlan.Planned(
        sdkTransferPlan(
            feeCredits = feeCredits,
            recipientCredits = recipientCredits,
            totalDebitedCredits = gross + feeCredits,
            kind = shieldedSpendKindFor(to),
            amount = gross,
            coreFeePerByte = if (toCore) WithdrawalCoreFeeRate.duffsPerByte() else 0
        ),
        walletIdHex
    )
}
