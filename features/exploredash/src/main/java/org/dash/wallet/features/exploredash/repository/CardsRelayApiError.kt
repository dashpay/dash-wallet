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

package org.dash.wallet.features.exploredash.repository

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.dash.wallet.common.data.ServiceName

/**
 * A CardsRelay error response: HTTP [httpStatus] with the body `{code, message, fields}` and, for a few
 * codes, `retryAfter` or `attemptsLeft` beside `code`. Screens branch on [code], never on [message]
 * (safe to log, not for display).
 *
 * [isAuthInvalid] (401, a token was refused) and [isTemporary] (503, retry, stay signed in) are kept apart:
 * CardsRelay returns 503 for any failure on its side, never 401.
 */
data class CardsRelayApiError(
    val httpStatus: Int?,
    /** Stable UPPER_SNAKE code. A 404 without a body is read as [NOT_FOUND], as the guide asks. */
    val code: String?,
    val message: String?,
    /** The inputs the error concerns, by name, as strings. Empty when the body has none. */
    val fields: Map<String, String>,
    /** Seconds to wait before retrying, on 429 and REQUEST_IN_PROGRESS. */
    val retryAfterSeconds: Int?,
    /** Code tries left, on CODE_INVALID. */
    val attemptsLeft: Int?
) {
    val isAuthInvalid: Boolean
        get() = httpStatus == 401 || code == AUTH_INVALID

    val isTemporary: Boolean
        get() = !isAuthInvalid && (httpStatus == 503 || code == SERVICE_UNAVAILABLE)

    companion object {
        const val AUTH_INVALID = "AUTH_INVALID"
        const val SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE"
        const val NOT_FOUND = "NOT_FOUND"
        const val RATE_LIMITED = "RATE_LIMITED"
        const val CODE_INVALID = "CODE_INVALID"
        const val CODE_EXPIRED = "CODE_EXPIRED"
        const val TOO_MANY_ATTEMPTS = "TOO_MANY_ATTEMPTS"
        const val VALIDATION_ERROR = "VALIDATION_ERROR"

        /** The CardsRelay error behind [ex], or null when [ex] is from another provider or has no HTTP status. */
        fun of(ex: CTXSpendException): CardsRelayApiError? {
            if (ex.serviceName != ServiceName.CardsRelay || ex.errorCode == null) {
                return null
            }
            return parse(ex.errorCode, ex.errorBody)
        }

        /** Never throws: a body that is not a JSON object leaves every body field empty. */
        fun parse(httpStatus: Int?, body: String?): CardsRelayApiError {
            val json = try {
                body?.takeIf { it.isNotBlank() }?.let { JsonParser().parse(it) } // gson 2.8.5: no parseString
                    ?.takeIf { it.isJsonObject }?.asJsonObject
            } catch (e: Exception) {
                null
            }
            val code = json?.string("code") ?: if (httpStatus == 404) NOT_FOUND else null
            return CardsRelayApiError(
                httpStatus = httpStatus,
                code = code,
                message = json?.string("message"),
                fields = json?.get("fields")?.takeIf { it.isJsonObject }?.asJsonObject?.let { fields ->
                    fields.entrySet().mapNotNull { (name, value) -> value.asText()?.let { name to it } }.toMap()
                } ?: emptyMap(),
                retryAfterSeconds = json?.int("retryAfter"),
                attemptsLeft = json?.int("attemptsLeft")
            )
        }

        private fun JsonObject.string(name: String): String? =
            get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        private fun JsonObject.int(name: String): Int? {
            val value = get(name)?.takeIf { it.isJsonPrimitive } ?: return null
            return try {
                value.asBigDecimal.toInt()
            } catch (e: NumberFormatException) {
                null
            }
        }

        /** A field's value as text: a string or number as is, the first entry of a list. */
        private fun JsonElement.asText(): String? = when {
            isJsonPrimitive -> asString
            isJsonArray -> asJsonArray.firstOrNull()?.takeIf { it.isJsonPrimitive }?.asString
            else -> null
        }
    }
}
