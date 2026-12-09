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

package org.dash.wallet.common.util

import okhttp3.logging.HttpLoggingInterceptor
import org.dash.wallet.common.BuildConfig

/**
 * Masks service credentials in text bound for a log: access and refresh
 * tokens, passwords, one-time codes, OAuth authorization codes, client secrets
 * and API keys, in JSON bodies, form bodies and query strings, HTTP headers
 * and `Bearer` values. It also masks gift card redemption values (card number,
 * PIN, claim code and links), which may be logged in full only on a test
 * network (rule 6.1, [LogPrivacy]).
 *
 * Logs leave the device in support reports, so no service credential may be
 * written to one. Every HTTP client that logs traffic does so through
 * [httpLoggingInterceptor], and the report redacts the files it attaches as a
 * second line of defence for logs written before this existed. The report
 * masks redemption values on every network.
 */
object CredentialRedactor {
    const val MASK = "██"

    /**
     * JSON, form and query keys whose value is a credential. Matched ignoring
     * case. `code` is the OAuth authorization code (`code=` in a form or query)
     * and CTX's email login code (a JSON string); a numeric JSON `code`, such
     * as a status, is not a string value and stays readable. `deletehash` is
     * Imgur's credential for deleting the uploaded avatar. `osk` and `pk` are
     * the keys an invite link carries to spend its funds (shielded and L1).
     * ZenLedger's signup link and `aggcode` import the user's addresses into
     * whoever opens them.
     */
    private val SECRET_KEYS = listOf(
        "access_token", "accessToken", "refresh_token", "refreshToken", "id_token", "idToken", "token",
        "client_secret", "clientSecret", "password", "generatedPassword", "otp", "code", "api_key", "apiKey",
        "x-api-key", "authorization", "deletehash", "osk", "pk", "signup_url", "signupUrl", "aggcode"
    )

    /**
     * JSON keys whose string value redeems a gift card: CTX's `number`, `pin`,
     * `barcodeUrl` and `redeemUrl`, PiggyCards' `claimCode`, `claimPin`,
     * `claimLink` and `barcodelink`. JSON only: as `key=` these names are too
     * common in ordinary log lines.
     */
    private val REDEMPTION_KEYS = listOf(
        "number", "pin", "barcodeUrl", "barcodelink", "redeemUrl", "redeemUrlChallenge",
        "claimCode", "claimPin", "claimLink"
    )

    /** Headers that carry a credential. [HttpLoggingInterceptor.redactHeader] takes each of them. */
    private val SECRET_HEADERS = listOf(
        "Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "x-api-key", "OTP-Token", "CB-2FA-TOKEN"
    )

    private fun alternation(names: List<String>) = names.joinToString("|") { Regex.escape(it) }

    private fun jsonValue(keys: List<String>) = Regex(
        "\"(${alternation(keys)})\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"",
        RegexOption.IGNORE_CASE
    )
    private val jsonValue = jsonValue(SECRET_KEYS)
    private val redemptionJsonValue = jsonValue(REDEMPTION_KEYS)
    private val formValue = Regex(
        "(?<![A-Za-z0-9_-])(${alternation(SECRET_KEYS)})=[^&\\s\"']+",
        RegexOption.IGNORE_CASE
    )
    private val headerValue = Regex(
        "(?<![A-Za-z0-9_-])(${alternation(SECRET_HEADERS)})\\s*:\\s*[^\\r\\n]+",
        RegexOption.IGNORE_CASE
    )
    /**
     * A credential key and value percent-encoded inside another parameter, as
     * in an AppsFlyer link's `af_dp=dashpay%3A%2F%2Finvite%3F...%26osk%3D<key>`.
     */
    private val encodedFormValue = Regex(
        "(?:(?<=%26|%3F)|(?<![A-Za-z0-9_-]))(${alternation(SECRET_KEYS)})%3D[^&%\\s\"']+",
        RegexOption.IGNORE_CASE
    )

    /** An Imgur image URL whose last segment is the delete hash: `DELETE /3/image/<deletehash>`. */
    private val imgurImageUrl = Regex("(api\\.imgur\\.com/3/image/)[A-Za-z0-9]+", RegexOption.IGNORE_CASE)

    /** A URL, with its scheme and host as group 1 and the rest after it. */
    private val urlPathAndQuery = Regex("(https?://[^/\\s?#]+)[^\\s]*", RegexOption.IGNORE_CASE)

    /** The exchangerate-api.com URL, whose first path segment after `/v6/` is the API key. */
    private val exchangeRateApiKey = Regex("(exchangerate-api\\.com/v6/)[A-Za-z0-9]+", RegexOption.IGNORE_CASE)
    private val bearerValue = Regex("\\bBearer\\s+[A-Za-z0-9._~+/=-]+", RegexOption.IGNORE_CASE)

    /** A credential's JSON key ending a line, its value on the next. */
    private val danglingJsonKey =
        Regex("\"(${alternation(SECRET_KEYS + REDEMPTION_KEYS)})\"\\s*:\\s*$", RegexOption.IGNORE_CASE)
    private val firstJsonString = Regex("\"(?:[^\"\\\\]|\\\\.)*\"")

    /** Cheap first pass: most log lines name none of these and skip the patterns. */
    private val mayContainSecret = Regex(
        "token|password|secret|otp|api.?key|authoriz|cookie|bearer|2fa|code|deletehash|imgur|osk|pk|" +
            "signup|aggcode|exchangerate|" +
            "number|pin|claim|barcode|redeem",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns [text] with every credential value replaced by [MASK], and every
     * gift card redemption value too unless [maskRedemptionValues] is false
     * (a live log on a test network, see [LogPrivacy.fullDetail]).
     */
    @JvmStatic
    @JvmOverloads
    fun redact(text: String, maskRedemptionValues: Boolean = true): String {
        if (!mayContainSecret.containsMatchIn(text)) {
            return text
        }
        var result = jsonValue.replace(text) { "\"${it.groupValues[1]}\":\"$MASK\"" }
        if (maskRedemptionValues) {
            result = redemptionJsonValue.replace(result) { "\"${it.groupValues[1]}\":\"$MASK\"" }
        }
        result = headerValue.replace(result) { "${it.groupValues[1]}: $MASK" }
        result = formValue.replace(result) { "${it.groupValues[1]}=$MASK" }
        result = encodedFormValue.replace(result) { "${it.groupValues[1]}%3D$MASK" }
        result = imgurImageUrl.replace(result) { "${it.groupValues[1]}$MASK" }
        result = exchangeRateApiKey.replace(result) { "${it.groupValues[1]}$MASK" }
        return bearerValue.replace(result) { "Bearer $MASK" }
    }

    /**
     * Redacts a log one line at a time, for text written before the HTTP
     * loggers masked it. A line-by-line [redact] would miss a credential in
     * JSON split across lines, `"refreshToken":` ending one line and its value
     * starting the next, so a key left without its value masks the first
     * string on the next non-blank line, after any timestamp or tag prefix.
     * One instance per log: it remembers the previous line.
     */
    class LineRedactor {
        private var valueExpected = false

        /** Returns [line], which may end with its terminator, redacted. */
        fun redact(line: String): String {
            var text = line
            if (valueExpected && text.isNotBlank()) {
                text = firstJsonString.replaceFirst(text, "\"$MASK\"")
            }
            text = CredentialRedactor.redact(text)
            if (text.isNotBlank()) {
                valueExpected = danglingJsonKey.containsMatchIn(text)
            }
            return text
        }
    }

    /**
     * The HTTP logger every client in the app uses: one policy (rule 6.10).
     *
     * Full bodies when [fullDetail], which a caller passes only for a service
     * whose test backend it is talking to on a test network
     * ([LogPrivacy.fullDetail]), or when a developer sets `httpBodyLogging=true`
     * in local.properties ([developerOverride], debug builds only). Otherwise
     * request lines only (method, URL, status, timing). Never decided by
     * `BuildConfig.DEBUG`: `prodDebug` is mainnet on the live services.
     *
     * Credentials are masked in every case, and gift card redemption values
     * unless bodies are logged in full. [hostOnlyUrls] logs each URL as its
     * scheme and host, for a client whose paths are private, such as payment
     * invoices. [sink] is the caller's slf4j logger, so every client writes to
     * both wallet.log and logcat.
     */
    @JvmStatic
    @JvmOverloads
    fun httpLoggingInterceptor(
        fullDetail: Boolean,
        hostOnlyUrls: Boolean = false,
        developerOverride: Boolean = BuildConfig.HTTP_BODY_LOGGING,
        sink: HttpLoggingInterceptor.Logger
    ): HttpLoggingInterceptor {
        val bodies = fullDetail || developerOverride
        val shortenUrls = hostOnlyUrls && !bodies
        return HttpLoggingInterceptor { message ->
            val text = if (shortenUrls) urlPathAndQuery.replace(message) { it.groupValues[1] } else message
            sink.log(redact(text, maskRedemptionValues = !bodies))
        }.apply {
            level = if (bodies) HttpLoggingInterceptor.Level.BODY else HttpLoggingInterceptor.Level.BASIC
            SECRET_HEADERS.forEach { redactHeader(it) }
        }
    }
}
