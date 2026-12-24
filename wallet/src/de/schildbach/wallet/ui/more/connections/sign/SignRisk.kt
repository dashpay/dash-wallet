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

package de.schildbach.wallet.ui.more.connections.sign

import java.math.BigInteger

/** How much a request can harm its user. Anything above [NORMAL] gets its own warning and always needs the PIN. */
enum class SignRiskLevel { NORMAL, HIGH, CRITICAL }

/** Why a request is not an ordinary one. It is what the request does, never which key signs it. */
enum class SignRisk(val level: SignRiskLevel) {
    ADDS_MASTER_KEY(SignRiskLevel.CRITICAL),
    ADDS_UNLIMITED_KEY(SignRiskLevel.CRITICAL),
    DISABLES_MASTER_KEY(SignRiskLevel.HIGH),
    SHIELDS_TO_UNKNOWN(SignRiskLevel.HIGH),
    GIVES_AWAY_USERNAME(SignRiskLevel.HIGH),
    GIVES_AWAY_DOCUMENT(SignRiskLevel.HIGH),
    ISSUES_TOKENS(SignRiskLevel.HIGH),
    UPDATES_CONTRACT(SignRiskLevel.HIGH),

    /** The wallet has no name for the action, so it cannot rule out any of the above. */
    UNKNOWN_ACTION(SignRiskLevel.HIGH)
}

internal val List<SignRisk>.level: SignRiskLevel get() = maxOfOrNull { it.level } ?: SignRiskLevel.NORMAL

/** What a request takes from the identity's balance, in credits. */
data class SignCost(
    /** What the request moves away: amounts, prices and a prefunded vote. */
    val spent: BigInteger,
    /** What Platform is expected to charge on top. An estimate: the real fee is known only after execution. */
    val fee: BigInteger
) {
    val total: BigInteger get() = spent + fee
}

/** The estimated fee: [processing] grows with the app's fee increase, [storage] does not. */
private class FeeParts(val processing: Long, val storage: Long)

/** rs-platform-version `FeeStorageVersion`: disk usage plus processing, in credits a byte. */
private const val STORAGE_CREDITS_PER_BYTE = 27_400L

/** Indexes and tree nodes written next to the bytes of a transition. */
private const val STORAGE_OVERHEAD_BYTES = 600L
private const val PROCESSING_CREDITS = 6_000_000L
private const val WITHDRAWAL_CREDITS = 400_000_000L
private const val TRANSFER_CREDITS = 8_000_000L
private const val ADDRESS_OUTPUT_CREDITS = 6_500_000L
private const val SHIELD_CREDITS = 150_000_000L

/** `FeeDataContractRegistrationVersion`: 0.1 DASH for a contract and 0.02 DASH for each document type. */
private const val CONTRACT_REGISTRATION_CREDITS = 10_000_000_000L
private const val DOCUMENT_TYPE_REGISTRATION_CREDITS = 2_000_000_000L

internal fun signCost(effects: List<SignEffect>, transitionBytes: Int, feeIncreasePercent: Int): SignCost {
    val parts = effects.map { effect ->
        when (effect) {
            is SignEffect.CreditTransfer -> FeeParts(TRANSFER_CREDITS, 0)
            is SignEffect.Withdrawal -> FeeParts(WITHDRAWAL_CREDITS, 0)
            is SignEffect.ToAddress -> FeeParts(0, ADDRESS_OUTPUT_CREDITS)
            is SignEffect.Shield -> FeeParts(SHIELD_CREDITS, 0)
            is SignEffect.Contract -> FeeParts(
                PROCESSING_CREDITS,
                if (effect.isNew) {
                    CONTRACT_REGISTRATION_CREDITS + DOCUMENT_TYPE_REGISTRATION_CREDITS * effect.documentTypes.size
                } else {
                    0
                }
            )
            is SignEffect.Document, is SignEffect.Token -> FeeParts(
                PROCESSING_CREDITS,
                STORAGE_OVERHEAD_BYTES * STORAGE_CREDITS_PER_BYTE
            )
            is SignEffect.KeyAdded, is SignEffect.KeyDisabled, is SignEffect.KeyLimits, is SignEffect.Other ->
                FeeParts(PROCESSING_CREDITS / 2, 0)
        }
    }
    val stored = if (effects.any { it.storesItsBytes }) transitionBytes * STORAGE_CREDITS_PER_BYTE else 0L
    val processing = BigInteger.valueOf(parts.sumOf { it.processing })
        .multiply(BigInteger.valueOf(100L + feeIncreasePercent)).divide(BigInteger.valueOf(100))
    val spent = effects.fold(BigInteger.ZERO) { sum, effect -> sum + effect.spentCredits }
    return SignCost(spent, processing + BigInteger.valueOf(parts.sumOf { it.storage } + stored))
}

/** The kinds whose bytes stay in Platform's state. */
private val SignEffect.storesItsBytes: Boolean
    get() = when (this) {
        is SignEffect.KeyAdded, is SignEffect.Contract, is SignEffect.Document -> true
        else -> false
    }

private val SignEffect.spentCredits: BigInteger
    get() = when (this) {
        is SignEffect.CreditTransfer -> credits
        is SignEffect.Withdrawal -> credits
        is SignEffect.ToAddress -> credits
        is SignEffect.Shield -> credits
        is SignEffect.Document -> (credits.takeIf { action == DOCUMENT_PURCHASE } ?: BigInteger.ZERO) +
            (votingCredits ?: BigInteger.ZERO)
        is SignEffect.Token -> credits ?: BigInteger.ZERO
        else -> BigInteger.ZERO
    }

internal const val DOCUMENT_PURCHASE = "Purchase"

/** Names an owner can give away or put up for sale: usernames are `domain` documents of the DPNS contract. */
private const val DPNS_CONTRACT = "GWRSAVFMjXx8HpQFaNJMqBV7MBgMK4br5UESsB4S31Ec"
private const val DPNS_DOMAIN = "domain"

internal fun riskOf(effect: SignEffect): SignRisk? = when (effect) {
    is SignEffect.KeyAdded -> when {
        effect.key.isMaster -> SignRisk.ADDS_MASTER_KEY
        effect.key.isUnlimited && effect.key.canSpend -> SignRisk.ADDS_UNLIMITED_KEY
        else -> null
    }
    is SignEffect.KeyDisabled -> SignRisk.DISABLES_MASTER_KEY.takeIf { effect.key.isMaster }
    is SignEffect.Shield -> SignRisk.SHIELDS_TO_UNKNOWN
    is SignEffect.Contract -> SignRisk.UPDATES_CONTRACT.takeIf { !effect.isNew }
    is SignEffect.Document -> when (effect.action) {
        "Transfer", "UpdatePrice" ->
            if (effect.contractId == DPNS_CONTRACT && effect.documentType == DPNS_DOMAIN) {
                SignRisk.GIVES_AWAY_USERNAME
            } else {
                SignRisk.GIVES_AWAY_DOCUMENT
            }
        "Create", "Replace", "Delete", "IndexOnlyDelete", "Erase", DOCUMENT_PURCHASE -> null
        else -> SignRisk.UNKNOWN_ACTION
    }
    is SignEffect.Token -> when (effect.action) {
        "Mint", "Burn", "Freeze", "Unfreeze", "DestroyFrozenFunds", "EmergencyAction", "ConfigUpdate",
        "SetPriceForDirectPurchase" -> SignRisk.ISSUES_TOKENS
        "Transfer", "Claim", ACTION_DIRECT_PURCHASE -> null
        else -> SignRisk.UNKNOWN_ACTION
    }
    is SignEffect.Other -> SignRisk.UNKNOWN_ACTION.takeIf { effect.kindName !in HARMLESS_KINDS }
    is SignEffect.CreditTransfer, is SignEffect.Withdrawal, is SignEffect.ToAddress, is SignEffect.KeyLimits -> null
}

/** Kinds shown by their decoded fields alone that move nothing out of the identity. */
private val HARMLESS_KINDS = setOf("MasternodeVote", "ContractUserModeration", "ContractFeeClaim")
