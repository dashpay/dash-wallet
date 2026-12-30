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

private const val MASK = "██"

/** An address, memo or similar: a long run of letters and digits, but not a class name such as an exception's. */
private val longId = Regex("(?=[A-Za-z:]*\\d)[A-Za-z0-9:]{20,}|(?![A-Za-z]*(?:Exception|Error)\\b)[A-Za-z0-9:]{32,}")
private val number = Regex("(?<![A-Za-z])\\d[\\d.,]*")
private val errorCode = Regex("\"(?:error|code|errorCode)\"\\s*:\\s*\"([A-Za-z0-9_.-]{1,64})\"")

/**
 * A swap provider's error message as a log line may show it: its words and error code, without the
 * amounts and addresses it can repeat from the request (rule 6.1).
 */
fun swapErrorForLog(message: String?): String =
    message?.replace(longId, MASK)?.replace(number, MASK) ?: "no message"

/** Only the error codes in a provider's JSON error body, never the body itself (rule 6.10). */
internal fun swapErrorCodes(body: String?): String =
    errorCode.findAll(body.orEmpty()).map { it.groupValues[1] }.distinct().joinToString().ifEmpty { "no error code" }
