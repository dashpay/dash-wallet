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

import de.schildbach.wallet.ui.more.connections.formatDash
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.ParsedBatchedTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel
import java.math.BigInteger

/** One thing the request does, as the approval sheet lists it. Ids are full base58; amounts are exact. */
sealed class SignEffect {
    data class CreditTransfer(val dash: String, val recipientId: String) : SignEffect()

    data class KeyAdded(val key: KeyDetails) : SignEffect()
    data class KeyDisabled(val key: KeyDetails) : SignEffect()

    data class Document(
        val action: String,
        val documentType: String,
        val documentId: String,
        val contractId: String,
        /** A purchase or asking price. */
        val dash: String?,
        val recipientId: String?
    ) : SignEffect()

    data class Token(
        val action: String,
        val tokenId: String,
        val contractId: String,
        /** Tokens moved, in the token's smallest unit: the link does not say how many decimals it has. */
        val units: String?,
        /** The total price of a direct purchase. */
        val dash: String?,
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
    val budgetDash: String?,
    /** Block time in milliseconds; null when it never expires. */
    val expiresAt: Long?,
    val readOnly: Boolean
)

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
    /** A MASTER key is added; it can change every key of the identity. */
    val addsMasterKey: Boolean,
    val disablesMasterKey: Boolean
)

/** The transition cannot be shown in full, so it must not be offered for approval. */
class IncompleteDescriptionException : Exception("The decoded transition has fields that cannot be shown")

private const val ACTION_DIRECT_PURCHASE = "DirectPurchase"

/** What [transition] does. [disabledKeys] are the keys it disables, which it names only by id. */
internal fun describe(
    transition: ParsedStateTransition,
    disabledKeys: List<IdentityPubkey> = emptyList()
): SignSummary {
    val kind = transition.kind
    val effects = when (kind) {
        is ParsedStateTransitionKind.CreditTransfer ->
            listOf(SignEffect.CreditTransfer(dash(kind.amount), Base58.encode(kind.recipientId)))
        is ParsedStateTransitionKind.IdentityUpdate ->
            kind.addPublicKeys.map { SignEffect.KeyAdded(details(it)) } + kind.disablePublicKeyIds.map { id ->
                val key = disabledKeys.firstOrNull { it.keyId == id } ?: throw IncompleteDescriptionException()
                SignEffect.KeyDisabled(details(key))
            }
        is ParsedStateTransitionKind.Batch -> kind.transitions.map(::batched)
        is ParsedStateTransitionKind.DataContractCreate -> listOf(
            SignEffect.Contract(
                true,
                Base58.encode(kind.contract.contractId),
                kind.contract.documentTypeNames.map(::safeText)
            )
        )
        is ParsedStateTransitionKind.DataContractUpdate -> listOf(
            SignEffect.Contract(
                false,
                Base58.encode(kind.contract.contractId),
                kind.contract.documentTypeNames.map(::safeText)
            )
        )
        ParsedStateTransitionKind.Other -> listOf(SignEffect.Other(safeText(transition.kindName)))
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
        addsMasterKey = effects.any { it is SignEffect.KeyAdded && it.key.securityLevel == SecurityLevel.MASTER },
        disablesMasterKey = effects.any { it is SignEffect.KeyDisabled && it.key.securityLevel == SecurityLevel.MASTER }
    )
}

private fun details(key: IdentityPubkey) = KeyDetails(
    id = key.keyId,
    purpose = key.purpose,
    securityLevel = key.securityLevel,
    type = key.keyType,
    data = key.pubkeyBytes.joinToString("") { "%02x".format(it) },
    bounds = when (val bounds = key.contractBounds) {
        null -> null
        is ContractBounds.SingleContract -> KeyBounds.Contract(Base58.encode(bounds.contractId))
        is ContractBounds.SingleContractDocumentType ->
            KeyBounds.DocumentType(Base58.encode(bounds.contractId), safeText(bounds.documentTypeName))
        is ContractBounds.ContractGroup -> KeyBounds.Group(Base58.encode(bounds.contractGroupId))
    },
    budgetDash = key.totalBudget?.let { formatDash(BigInteger.valueOf(it)) },
    expiresAt = key.expiresAt,
    readOnly = key.readOnly
)

private fun batched(row: ParsedBatchedTransition): SignEffect = when (row) {
    is ParsedBatchedTransition.Document -> SignEffect.Document(
        action = safeText(row.action),
        documentType = safeText(row.documentType),
        documentId = Base58.encode(row.documentId),
        contractId = Base58.encode(row.dataContractId),
        dash = row.amount?.let(::dash),
        recipientId = row.recipientId?.let(Base58::encode)
    )
    is ParsedBatchedTransition.Token -> {
        val isPurchase = row.action == ACTION_DIRECT_PURCHASE
        SignEffect.Token(
            action = safeText(row.action),
            tokenId = Base58.encode(row.tokenId),
            contractId = Base58.encode(row.dataContractId),
            units = (if (isPurchase) row.tokenCount else row.amount)?.toString(),
            dash = row.amount?.takeIf { isPurchase }?.let(::dash),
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

/** Platform credits (a u64) as an exact DASH amount. */
private fun dash(credits: ULong): String = formatDash(BigInteger(credits.toString()))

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
