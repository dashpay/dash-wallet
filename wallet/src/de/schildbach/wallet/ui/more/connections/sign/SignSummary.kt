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

import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.Bech32m
import de.schildbach.wallet.service.platform.sdk.PLATFORM_P2PKH_TYPE_BYTE
import de.schildbach.wallet.service.platform.sdk.PLATFORM_P2SH_TYPE_BYTE
import de.schildbach.wallet.service.platform.sdk.decodeCoreScriptAddress
import de.schildbach.wallet.service.platform.sdk.hexOf
import de.schildbach.wallet.service.platform.sdk.platformHrp
import org.bitcoinj.core.Base58
import org.bitcoinj.core.NetworkParameters
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.ParsedBatchedTransition
import org.dashfoundation.dashsdk.identity.ParsedDataContract
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel
import java.math.BigInteger

/** One thing the request does, as the approval sheet lists it. Ids are full base58; amounts are exact, in credits. */
sealed class SignEffect {
    data class CreditTransfer(val credits: BigInteger, val recipientId: String) : SignEffect()

    /**
     * [address] is null when the wallet cannot show one; without a script, the masternode's own address is paid.
     * [maxCoreFee] duffs of it can go to the Core fee.
     */
    data class Withdrawal(
        val credits: BigInteger,
        val address: String?,
        val hasScript: Boolean,
        val maxCoreFee: Long = 0
    ) : SignEffect()

    /** One output of a transfer to Platform addresses. */
    data class ToAddress(val credits: BigInteger, val address: String) : SignEffect()
    data class Shield(val credits: BigInteger) : SignEffect()

    /** New limits of an existing key; a null one stays as it is. [key] is what the wallet knows of the key. */
    data class KeyLimits(
        val keyId: Int,
        val key: KeyDetails?,
        val budgetCredits: BigInteger?,
        val expiresAt: Long?
    ) : SignEffect()

    data class KeyAdded(val key: KeyDetails) : SignEffect()
    data class KeyDisabled(val key: KeyDetails) : SignEffect()

    data class Document(
        val action: String,
        val documentType: String,
        val documentId: String,
        val contractId: String,
        /** A purchase or asking price. */
        val credits: BigInteger?,
        val recipientId: String?,
        /** Set aside for the vote on a contested name. */
        val votingCredits: BigInteger? = null
    ) : SignEffect()

    data class Token(
        val action: String,
        val tokenId: String,
        val contractId: String,
        /** Tokens moved, in the token's smallest unit: the link does not say how many decimals it has. */
        val units: String?,
        /** The total price of a direct purchase. */
        val credits: BigInteger?,
        val recipientId: String?
    ) : SignEffect()

    data class Contract(
        val isNew: Boolean,
        val contractId: String,
        val documentTypes: List<String>
    ) : SignEffect()

    /** A kind without its own description; the decoded fields say what it does. */
    data class Other(val kindName: String) : SignEffect()
}

data class KeyDetails(
    val id: Int,
    val purpose: KeyPurpose,
    val securityLevel: SecurityLevel,
    val type: KeyType,
    /** The key's data as hex: a public key, or the hash of one. */
    val data: String,
    val bounds: KeyBounds?,
    /** What the key may spend in total; null when it has no budget. */
    val budgetCredits: BigInteger?,
    /** Block time in milliseconds; null when it never expires. */
    val expiresAt: Long?,
    val readOnly: Boolean
) {
    val isMaster: Boolean get() = securityLevel == SecurityLevel.MASTER

    /**
     * Only a contract limits what a key can do: a budget counts credits, not tokens, and can be as high as the
     * app likes, and an expiry limits nothing until then.
     */
    val isUnlimited: Boolean get() = bounds == null

    /** A transfer key, or any key at this level, can move the identity's credits. */
    val canSpend: Boolean get() = purpose == KeyPurpose.TRANSFER || securityLevel == SecurityLevel.CRITICAL
}

sealed class KeyBounds {
    data class Contract(val contractId: String) : KeyBounds()
    data class DocumentType(val contractId: String, val documentType: String) : KeyBounds()
    data class Group(val groupId: String) : KeyBounds()
}

data class SignSummary(
    val effects: List<SignEffect>,
    /** Decoded fields the effects do not cover. Not empty means they must be read before approving. */
    val decodedFields: List<String>,
    /** Percent added to the network fee. */
    val feeIncreasePercent: Int,
    val cost: SignCost,
    /** The SDK's name of the kind, without anything the request itself says. */
    val kindName: String = ""
) {
    val risks: List<SignRisk> = effects.mapNotNull(::riskOf).distinct()

    /** Gets its own warning and always needs the PIN. */
    val isRisky: Boolean get() = risks.level != SignRiskLevel.NORMAL

    /** A MASTER key is added or disabled; whoever holds one controls the identity. */
    val changesMasterKey: Boolean =
        SignRisk.ADDS_MASTER_KEY in risks || SignRisk.DISABLES_MASTER_KEY in risks

    /** The data contracts the request acts on, by id only: the wallet vouches for no name. */
    val contractIds: List<String> = effects.mapNotNull {
        when (it) {
            is SignEffect.Document -> it.contractId
            is SignEffect.Token -> it.contractId
            is SignEffect.Contract -> it.contractId
            else -> null
        }
    }.distinct()

    /** The identities the request names besides the signer. */
    val recipientIds: List<String> = effects.mapNotNull {
        when (it) {
            is SignEffect.CreditTransfer -> it.recipientId
            is SignEffect.Document -> it.recipientId
            is SignEffect.Token -> it.recipientId
            else -> null
        }
    }.distinct()
}

/** The transition cannot be shown in full, so it must not be offered for approval. */
class IncompleteDescriptionException : Exception("The decoded transition has fields that cannot be shown")

internal const val ACTION_DIRECT_PURCHASE = "DirectPurchase"

/**
 * What [transition] does. [namedKeys] are the identity's own keys it disables or changes, which it names
 * only by id.
 */
internal fun describe(
    transition: ParsedStateTransition,
    namedKeys: List<IdentityPubkey> = emptyList(),
    network: NetworkParameters = Constants.NETWORK_PARAMETERS
): SignSummary {
    val kind = transition.kind
    val effects = when (kind) {
        is ParsedStateTransitionKind.CreditTransfer ->
            listOf(SignEffect.CreditTransfer(credits(kind.amount), Base58.encode(kind.recipientId)))
        is ParsedStateTransitionKind.IdentityUpdate ->
            kind.addPublicKeys.map { SignEffect.KeyAdded(details(it)) } + kind.disablePublicKeyIds.map { id ->
                val key = namedKeys.firstOrNull { it.keyId == id } ?: throw IncompleteDescriptionException()
                SignEffect.KeyDisabled(details(key))
            }
        is ParsedStateTransitionKind.Batch -> kind.transitions.map(::batched)
        is ParsedStateTransitionKind.DataContractCreate -> listOf(contract(true, kind.contract))
        is ParsedStateTransitionKind.DataContractUpdate -> listOf(contract(false, kind.contract))
        ParsedStateTransitionKind.Other -> fieldEffects(transition, namedKeys, network)
            ?: listOf(SignEffect.Other(safeText(transition.kindName)))
    }
    val rows = (kind as? ParsedStateTransitionKind.Batch)?.transitions.orEmpty()
    val rowMissing = rows.any { !it.complete && it.details.isNullOrBlank() }
    val fields = (listOfNotNull(transition.details) + rows.mapNotNull { it.details })
        .filter { it.isNotBlank() }
        .flatMap { inPieces(safeText(it, keepLineBreaks = true)) }
    if (rowMissing || effects.isEmpty() || (!transition.complete && fields.isEmpty())) {
        throw IncompleteDescriptionException()
    }
    return SignSummary(
        effects = effects,
        decodedFields = fields,
        feeIncreasePercent = transition.userFeeIncrease,
        cost = signCost(effects, transition.serialized.size, transition.userFeeIncrease),
        kindName = plainKindName(transition)
    )
}

private val PLAIN_NAME = Regex("[A-Za-z]{1,40}")

/** A batch's own name lists its actions, so it gets a fixed one; any other must be a plain word. */
private fun plainKindName(transition: ParsedStateTransition): String = when {
    transition.kind is ParsedStateTransitionKind.Batch -> "Batch"
    PLAIN_NAME.matches(transition.kindName) -> transition.kindName
    else -> "Unknown"
}

/** The effects of a kind the SDK only names, from its bytes, or null when the wallet cannot read them. */
private fun fieldEffects(
    transition: ParsedStateTransition,
    namedKeys: List<IdentityPubkey>,
    network: NetworkParameters
): List<SignEffect>? {
    val owner = transition.ownerId?.let(Base58::encode)
    val fields = transitionFields(transition.serialized)?.takeIf { it.identityId == owner } ?: return null
    return when (fields) {
        is TransitionFields.Withdrawal -> listOf(
            SignEffect.Withdrawal(
                fields.credits,
                fields.outputScript?.let { decodeCoreScriptAddress(it, network) },
                fields.outputScript != null,
                fields.maxCoreFee
            )
        )
        is TransitionFields.ToAddresses ->
            fields.outputs.map { SignEffect.ToAddress(it.credits, platformAddress(it, network)) }
        is TransitionFields.Shield -> listOf(SignEffect.Shield(fields.credits))
        is TransitionFields.KeyLimits -> {
            val keyId = fields.keyId.toInt()
            listOf(
                SignEffect.KeyLimits(
                    keyId,
                    namedKeys.firstOrNull { it.keyId == keyId }?.let(::details),
                    fields.budgetCredits,
                    fields.expiresAt?.min(BigInteger.valueOf(Long.MAX_VALUE))?.toLong()
                )
            )
        }
    }
}

private fun platformAddress(output: AddressOutput, network: NetworkParameters): String {
    val type = if (output.isScriptHash) PLATFORM_P2SH_TYPE_BYTE else PLATFORM_P2PKH_TYPE_BYTE
    val hrp = platformHrp(AddressNetwork.fromId(network.id))
    return Bech32m.encode(hrp, byteArrayOf(type.toByte()) + output.hash) ?: throw IncompleteDescriptionException()
}

private fun details(key: IdentityPubkey) = KeyDetails(
    id = key.keyId,
    purpose = key.purpose,
    securityLevel = key.securityLevel,
    type = key.keyType,
    data = hexOf(key.pubkeyBytes),
    bounds = when (val bounds = key.contractBounds) {
        null -> null
        is ContractBounds.SingleContract -> KeyBounds.Contract(Base58.encode(bounds.contractId))
        is ContractBounds.SingleContractDocumentType ->
            KeyBounds.DocumentType(Base58.encode(bounds.contractId), safeText(bounds.documentTypeName))
        is ContractBounds.ContractGroup -> KeyBounds.Group(Base58.encode(bounds.contractGroupId))
    },
    budgetCredits = key.totalBudget?.let { credits(it.toULong()) },
    expiresAt = key.expiresAt,
    readOnly = key.readOnly
)

private fun contract(isNew: Boolean, contract: ParsedDataContract) = SignEffect.Contract(
    isNew,
    Base58.encode(contract.contractId),
    contract.documentTypeNames.map(::safeText)
)

private fun batched(row: ParsedBatchedTransition): SignEffect = when (row) {
    is ParsedBatchedTransition.Document -> SignEffect.Document(
        action = safeText(row.action),
        documentType = safeText(row.documentType),
        documentId = Base58.encode(row.documentId),
        contractId = Base58.encode(row.dataContractId),
        credits = row.amount?.let(::credits),
        recipientId = row.recipientId?.let(Base58::encode),
        votingCredits = row.details?.let(::votingCredits)
    )
    is ParsedBatchedTransition.Token -> {
        val isPurchase = row.action == ACTION_DIRECT_PURCHASE
        SignEffect.Token(
            action = safeText(row.action),
            tokenId = Base58.encode(row.tokenId),
            contractId = Base58.encode(row.dataContractId),
            units = (if (isPurchase) row.tokenCount else row.amount)?.toString(),
            credits = row.amount?.takeIf { isPurchase }?.let(::credits),
            recipientId = row.recipientId?.let(Base58::encode)
        )
    }
}

/** A dump can be hundreds of kilobytes, which no screen lays out as one text. */
private const val PIECE_LENGTH = 2_000

internal fun inPieces(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + PIECE_LENGTH, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        add(text.substring(start, end))
        start = end
    }
}

/** Platform credits are a u64. */
private fun credits(value: ULong): BigInteger = BigInteger(value.toString())

/** The SDK writes this line itself, and escapes the line breaks of everything the request says. */
private val VOTING_BALANCE = Regex("^prefunded voting balance: (\\d{1,20}) credits for index ", RegexOption.MULTILINE)

private fun votingCredits(details: String): BigInteger? =
    VOTING_BALANCE.find(details)?.let { BigInteger(it.groupValues[1]) }

/**
 * [value] with every control, format (which includes the bidi overrides), separator and unassigned
 * character written out as `\u{...}`, so text from the request cannot reorder, hide or imitate
 * anything on the sheet.
 */
internal fun safeText(value: String, keepLineBreaks: Boolean = false): String = buildString(value.length) {
    var index = 0
    while (index < value.length) {
        val point = value.codePointAt(index)
        index += Character.charCount(point)
        val unsafe = when (Character.getType(point).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> true
            else -> false
        }
        if (unsafe && !(keepLineBreaks && point == '\n'.code)) {
            append("\\u{").append(Integer.toHexString(point)).append('}')
        } else {
            appendCodePoint(point)
        }
    }
}
