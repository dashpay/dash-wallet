/*
 * Copyright 2023 Dash Core Group.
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

package org.dash.wallet.integrations.maya.api

/** A provider's error code is one camelCase or snake_case word, such as `sellAssetAmountTooSmall`. */
private val leadingCode = Regex("^\\s*(unauthorized|[a-z]+(?:[A-Z_][A-Za-z]*)+)\\s*(?=:|$)")
private val exceptionName = Regex("^(?:[\\w$]+\\.)*([\\w$]*(?:Exception|Error))(?::\\s*|$)")
private val httpStatus = Regex("^HTTP \\d{3}\\b")
private val jsonErrorCode = Regex("\"(?:error|code|errorCode)\"\\s*:\\s*\"([A-Za-z0-9_-]{1,40})\"")

/** What Maya's node says in words, without a code. See `getMayaErrorType`. */
private val knownPhrases = listOf(
    "bad destination address",
    "failed to simulate swap",
    "trading is halted",
    "not enough asset to pay for fees"
)

/**
 * What a log line may show of a swap provider's error: an exception's type, an HTTP status, an error
 * code and the phrases this app knows. The rest is the provider's text, which can repeat the amount,
 * an address or a named account from the request (rule 6.1), so it is left out rather than scrubbed.
 */
fun swapErrorForLog(message: String?): String {
    if (message == null) {
        return "no message"
    }
    val exception = exceptionName.find(message)
    val text = if (exception != null) message.substring(exception.range.last + 1) else message
    val known = listOfNotNull(
        exception?.groupValues?.get(1),
        httpStatus.find(text)?.value,
        leadingCode.find(text)?.groupValues?.get(1)
    ) + knownPhrases.filter { text.contains(it) }
    return known.joinToString(": ").ifEmpty { "unrecognized error" }
}

/** Only the error codes in a provider's JSON error body, never the body itself (rule 6.10). */
internal fun swapErrorCodes(body: String?): String =
    jsonErrorCode.findAll(body.orEmpty())
        .map { it.groupValues[1] }
        .distinct()
        .joinToString()
        .ifEmpty { "no error code" }
