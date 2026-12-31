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

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import org.dash.wallet.common.BuildConfig
import java.util.concurrent.TimeUnit

/**
 * Masks private data in text bound for a log or a support report.
 *
 * Credentials, always: access and refresh tokens, passwords, one-time codes,
 * OAuth authorization codes, client secrets and API keys, in JSON bodies, form
 * bodies and query strings, HTTP headers and `Bearer` values, and a user name
 * and password in a URL.
 *
 * Everything else rule 6.1 keeps off a mainnet log, unless the caller asks for
 * [redact]'s `credentialsOnly`: gift card redemption values, swap amounts and
 * destinations, raw scanned input, and the path and query of every URL, which
 * can be an invoice, a barcode, an invite or an import link. Order numbers and
 * transaction ids stay: support needs them.
 *
 * Logs leave the device in support reports, so nothing private may be written
 * to one. Every HTTP client that logs traffic does so through
 * [httpLoggingInterceptor], and the report redacts what it attaches as a second
 * line of defence, on every network, for logs written by older versions. A log
 * format that carried private data stays recognised here after the line itself
 * is fixed (rule 6.11).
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
     * JSON keys whose value redeems a gift card: CTX's `number`, `pin`,
     * `barcodeUrl`, `barcodeContent` and `redeemUrl`, PiggyCards' `claimCode`,
     * `claimPin`, `claimLink` and `barcodelink`. JSON only: as `key=` some of
     * these names are too common in ordinary log lines ([redemptionTextValue]
     * covers the rest).
     */
    private val REDEMPTION_KEYS = listOf(
        "number", "pin", "cardNumber", "cardPin", "barcodeUrl", "barcodeContent", "barcodelink", "redeemUrl",
        "redeemUrlChallenge", "claimCode", "claimPin", "claimLink"
    )

    /** JSON keys of a swap's amounts, addresses and memo, as Maya and SwapKit spell them. */
    private val SWAP_KEYS = listOf(
        "sellAmount", "expectedBuyAmount", "expectedBuyAmountMaxSlippage", "expectedAmountOut", "expected_amount_out",
        "recommendedMinAmountIn", "recommended_min_amount_in", "input_amount", "output_amount", "fromAmount",
        "toAmount", "amount_from", "destination", "destinationAddress", "sourceAddress", "targetAddress",
        "depositAddress", "inboundAddress", "inbound_address", "refundAddress", "refund_address", "fromAddress",
        "from_address", "toAddress", "to_address", "vaultAddress", "memo"
    )

    /**
     * JSON keys of an Uphold or Coinbase transfer, card or bank account. Released versions logged
     * every Uphold body, on mainnet too.
     */
    private val ACCOUNT_KEYS = listOf(
        "amount", "to", "address", "value", "balance", "available", "total", "base", "fee", "commission",
        "quote_size", "base_size", "accountName", "username", "iban", "bic"
    )

    /** Headers that carry a credential. [HttpLoggingInterceptor.redactHeader] takes each of them. */
    private val SECRET_HEADERS = listOf(
        "Authorization", "Proxy-Authorization", "Cookie", "Set-Cookie", "x-api-key", "OTP-Token", "CB-2FA-TOKEN"
    )

    private const val JSON_STRING = "\"(?:[^\"\\\\]|\\\\.)*\""

    private fun alternation(names: List<String>) = names.joinToString("|") { Regex.escape(it) }

    private fun jsonValue(keys: List<String>) = Regex(
        "\"(${alternation(keys)})\"\\s*:\\s*\"(?:[^\"\\\\]|\\\\.)*\"",
        RegexOption.IGNORE_CASE
    )
    private val jsonValue = jsonValue(SECRET_KEYS)
    private val privateJsonValue = Regex(
        "\"(?:(${alternation(REDEMPTION_KEYS)})\"\\s*:\\s*(?:$JSON_STRING|\\d[\\d.]{3,})" +
            "|(${alternation(SWAP_KEYS + ACCOUNT_KEYS)})\"\\s*:\\s*(?:$JSON_STRING|-?\\d[\\d.eE+-]*))",
        RegexOption.IGNORE_CASE
    )

    /** A Dash address under any key: Uphold returns a deposit address as `id` and `dash`. */
    private val jsonAddress = Regex("(\"\\w+\"\\s*:\\s*)\"[X7y8][1-9A-HJ-NP-Za-km-z]{33}\"")

    /** A gift card value in a data class's text or a `name: value` list. */
    private val redemptionTextValue = Regex(
        "\\b(cardNumber|cardPin|claimCode|claimPin|barcodeContent|barcodeValue)(\\s*[=:]\\s*)" +
            "(?!null\\b|N/A)[^,)\\s\"]+",
        RegexOption.IGNORE_CASE
    )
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

    /**
     * A URL, its slashes escaped or not: the scheme, any `user:password@`, the
     * host with its port, and the rest.
     */
    private val url = Regex(
        "(https?:(?:\\\\?/){2})([^/\\\\\\s?#\"'@]*@)?([^/\\\\\\s?#\"'@]+)([^\\s\"']*)",
        RegexOption.IGNORE_CASE
    )

    /** [url], percent-encoded inside another link, as the `r=` of a payment link. */
    private val encodedUrl = Regex(
        "(https?%3A%2F%2F)((?:(?!%2F)[^&\\s\"'])*?(?:%40|@))?((?:(?!%2F|%3F)[^&\\s\"'])+)([^&\\s\"']*)",
        RegexOption.IGNORE_CASE
    )

    /** A payment link's Bluetooth address and session. */
    private val bluetoothPaymentUrl = Regex("\\b(bt:)[0-9A-F]{12}[^\\s\"']*", RegexOption.IGNORE_CASE)

    /** A payment link: its scheme, then the address, amount and invoice it carries. */
    private val paymentUri = Regex(
        "\\b(?:(dash|darkcoin):(?=[A-Za-z0-9]{26,}|\\?)|([a-z]{3,16}):(?=[A-Za-z0-9]{26,}\\?))[^\\s\"'<>]+",
        RegexOption.IGNORE_CASE
    )

    /** The gift card services, whose order path ends in the order number that support looks up. */
    private val giftCardApiHost = Regex("(?:staging\\.)?spend\\.ctx\\.com|api\\.piggy\\.cards", RegexOption.IGNORE_CASE)
    private val orderPath = Regex("^(/(?:dash/v1/)?(?:gift-cards|orders)/[A-Za-z0-9-]{1,64})(?=\\?|#|$)")

    /**
     * The fixed text before input that a released version logged as the user scanned, pasted or opened
     * it, or before an exception that repeats it. Input can hold line breaks: see [LineRedactor].
     */
    private val RAW_INPUT_PREFIXES = listOf(
        "Processing deep link:",
        "Found deep link in key '[^']*':",
        "problem processing",
        "got invalid (?:bitcoin )?(?:uri|address):",
        "cannot classify[^:\\r\\n]*:(?= ')",
        // An input parser's exception, whose message was the input or repeated it. A bare class name stays.
        "(?:AddressFormatException|PaymentIntentParserException|PaymentURI\\$\\w+|URIParseException)[\\w$]*:" +
            "(?! [A-Z][A-Za-z]{3,40}[\\r\\n]*$)"
    )
    private val rawInputTail = Regex("(?:" + RAW_INPUT_PREFIXES.joinToString("|") + ")[^\\r\\n]")

    /**
     * Log lines of released versions that printed private data after a fixed
     * text: raw scanned input and links, Coinbase's tokens, gift card barcodes
     * and numbers, and swap amounts, addresses and memos. The fixed text stays
     * and the rest of the line is masked. The line that replaced one of these
     * is worded differently, so it stays readable in a report.
     */
    private val privateLineTail = Regex(
        "(" + (RAW_INPUT_PREFIXES + listOf(
            "lastCoinbase(?:Access|Refresh)Token [-=]+",
            "Amount received - DASH:",
            "Raw values - dashInStr:",
            "cannot base64url-decode:",
            "saving barcode for:",
            "ScanBarcode returned null:",
            "Failed to resize and decode barcode:",
            "Failed to save barcode for(?! card \\d)",
            "commitSwapTransaction\\([^,)\\s]*",
            "\\bquote(?: =|:|\\.amount)",
            "found an error:",
            "setting amount:",
            "\\bmemo:",
            "maya swap memo too long: \\d+ bytes \\(max \\d+\\):",
            "maya max sell(?:: re-quoting at the measured max deposit| aborted:)(?=[^\\r\\n]*\\d)",
            "onContinueClicked: amount(?! of )",
            "DEX buy: (?:receive screen|continue) for asset=\\S+(?= sellAmount=)",
            "deposit address changed on route refresh:",
            "createBuyOrder failed:",
            "swapkit deposit:",
            "swapkit max sell(?:: quoting the measured max deposit| aborted:)(?=[^\\r\\n]*\\d)",
            "swapkit fee skipped: type=\\S+(?= amount=)",
            "swapkit track\\((?:[0-9a-fA-F]{64}(?=\\)))?(?=[^)]*\\)(?: HTTP \\d+)?:)",
            "swapkit \\w+\\([^)]*\\):",
            "non-Maya deposit route returned a memo; not encoding it:",
            "maya swap deposit \\S+ failed shape verification:",
            "maya swap deposit \\S+: broadcasting(?= \\()"
        )).joinToString("|") + ")[^\\r\\n]+"
    )

    private const val REDACTED_TAIL = " $MASK"

    /** The exchangerate-api.com URL, whose first path segment after `/v6/` is the API key. */
    private val exchangeRateApiKey = Regex("(exchangerate-api\\.com/v6/)[A-Za-z0-9]+", RegexOption.IGNORE_CASE)
    private val bearerValue = Regex("\\bBearer\\s+[A-Za-z0-9._~+/=-]+", RegexOption.IGNORE_CASE)

    /** A credential's JSON key ending a line, its value on the next. */
    private val danglingJsonKey = Regex(
        "\"(${alternation(SECRET_KEYS + REDEMPTION_KEYS + SWAP_KEYS + ACCOUNT_KEYS)})\"\\s*:\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val firstJsonString = Regex("\"(?:[^\"\\\\]|\\\\.)*\"(\\s*:)?")

    /** A JSON number that is a whole value, unlike the digits of a time or process id in a log prefix. */
    private val jsonNumber = Regex("(?<![^\\s\\[])-?\\d[\\d.eE+-]*(?=\\s*(?:[,}\\]]|$))")

    /** Cheap first pass: most log lines name none of these and skip the patterns. */
    private val mayContainSecret = Regex(
        "token|password|secret|otp|api.?key|authoriz|cookie|bearer|2fa|code|deletehash|osk|pk|signup|aggcode|" +
            "https?[:%]|\\bbt:|number|pin|claim|barcode|redeem|amount|address|destination|memo|quote|swap|maya|" +
            "deep link|problem processing|got invalid|cannot classify|found an error|createBuyOrder|dash:|darkcoin:|" +
            "Exception|Raw values|\"\\s*:",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns [text] with its private data replaced by [MASK] and its URLs cut
     * to their host. With [credentialsOnly], for a live log on a test network
     * (see [LogPrivacy.fullDetail]), only credentials are masked.
     */
    @JvmStatic
    @JvmOverloads
    fun redact(text: String, credentialsOnly: Boolean = false): String {
        if (!mayContainSecret.containsMatchIn(text)) {
            return text
        }
        var result = if (credentialsOnly) dropUrlUsers(text) else redactPrivateData(text)
        result = jsonValue.replace(result) { "\"${it.groupValues[1]}\":\"$MASK\"" }
        result = headerValue.replace(result) { "${it.groupValues[1]}: $MASK" }
        result = formValue.replace(result) { "${it.groupValues[1]}=$MASK" }
        result = encodedFormValue.replace(result) { "${it.groupValues[1]}%3D$MASK" }
        result = imgurImageUrl.replace(result) { "${it.groupValues[1]}$MASK" }
        result = exchangeRateApiKey.replace(result) { "${it.groupValues[1]}$MASK" }
        return bearerValue.replace(result) { "Bearer $MASK" }
    }

    /** What rule 6.1 keeps off a mainnet log besides credentials. */
    private fun redactPrivateData(text: String): String {
        var result = privateLineTail.replace(text) { it.groupValues[1] + REDACTED_TAIL }
        result = privateJsonValue.replace(result) { "\"${it.groupValues[1]}${it.groupValues[2]}\":\"$MASK\"" }
        result = jsonAddress.replace(result) { "${it.groupValues[1]}\"$MASK\"" }
        result = redemptionTextValue.replace(result) { "${it.groupValues[1]}${it.groupValues[2]}$MASK" }
        result = bluetoothPaymentUrl.replace(result) { "${it.groupValues[1]}$MASK" }
        result = paymentUri.replace(result) { "${it.groupValues[1]}${it.groupValues[2]}:$MASK" }
        result = encodedUrl.replace(result) { it.groupValues[1] + it.groupValues[3] }
        return hostOnlyUrls(result)
    }

    /** Cuts every URL to its scheme and host; a gift card order's path stays, for its order number. */
    private fun hostOnlyUrls(text: String) = url.replace(text) {
        val (scheme, _, host, rest) = it.destructured
        val order = if (giftCardApiHost.matches(host)) orderPath.find(rest)?.value.orEmpty() else ""
        scheme + host + order
    }

    private fun dropUrlUsers(text: String): String {
        val plain = url.replace(text) { it.groupValues[1] + it.groupValues[3] + it.groupValues[4] }
        return encodedUrl.replace(plain) { it.groupValues[1] + it.groupValues[3] + it.groupValues[4] }
    }

    /** [text] redacted line by line with a [LineRedactor], for a text that can hold a stack trace or split JSON. */
    @JvmStatic
    fun redactLines(text: String): String {
        val redactor = LineRedactor()
        return text.lineSequence().joinToString("\n") { redactor.redact(it) }
    }

    /** Starts a log entry or a report section: a time near the start of the line, or a section title. */
    private val entryStart = Regex("^(?:.{0,40}?\\d{2}:\\d{2}:\\d{2}|=== )")

    /** What `logcat -v time` puts before every line of an entry: date, time, tag and process id. */
    private const val LOGCAT_PREFIX = "^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3} \\w/[^\\r\\n]*?\\(\\s*\\d+\\): "
    private val logcatPrefix = Regex(LOGCAT_PREFIX)

    /** A line with nothing after the prefix that logcat or the log file puts before a message. */
    private val blankMessage =
        Regex("(?:$LOGCAT_PREFIX(?:\\[[^\\]\\r\\n]*\\] )?|^\\d\\d:\\d\\d:\\d\\d \\[[^\\]\\r\\n]*\\] \\S+ - |^)\\s*$")
    private val stackFrame = Regex("^\\s*(?:at [\\w.$/<>]+\\(|\\.{3} \\d+ (?:more|common))")
    private val exceptionLine =
        Regex("^(\\s*(?:(?:Caused by|Wrapped by|Suppressed): )?(?:[\\w$]+\\.)+[\\w$]*(?:Exception|Error)):[^\\r\\n]+")
    private val lineText = Regex("[^\\r\\n]+")

    /**
     * Redacts a log one line at a time, for text written before the HTTP
     * loggers masked it. A line-by-line [redact] would miss a credential in
     * JSON split across lines, `"refreshToken":` ending one line and its value
     * starting the next, so a key left without its value masks the first
     * string or number on the next non-blank line, after any timestamp or tag
     * prefix.
     *
     * It would also miss the rest of a raw input that holds line breaks. After
     * a line in [RAW_INPUT_PREFIXES], each line up to the next entry is masked,
     * except stack frames and the exceptions' types. One instance per log: it
     * remembers the previous lines.
     */
    class LineRedactor {
        private var valueExpected = false

        /** In an entry that holds raw input, and in the input or a message that repeats it. */
        private var inRawInputEntry = false
        private var inRawInput = false
        private var entryPrefix = ""

        /** Returns [line], which may end with its terminator, redacted. */
        fun redact(line: String): String {
            val prefix = logcatPrefix.find(line)?.value.orEmpty()
            if (if (prefix.isEmpty()) entryStart.containsMatchIn(line) else prefix != entryPrefix) {
                inRawInputEntry = false
            }
            entryPrefix = prefix
            var text = if (inRawInputEntry) prefix + continueRawInput(line.substring(prefix.length)) else line
            if (rawInputTail.containsMatchIn(line)) {
                inRawInputEntry = true
                inRawInput = true
            }
            val isBlank = blankMessage.containsMatchIn(text)
            if (valueExpected && !isBlank) {
                text = maskSplitValue(text)
            }
            text = CredentialRedactor.redact(text)
            if (!isBlank) {
                valueExpected = danglingJsonKey.containsMatchIn(text)
            }
            return text
        }

        /** Masks the value [text] starts with: a string, unless it is the next key, or the numbers before it. */
        private fun maskSplitValue(text: String): String {
            val string = firstJsonString.find(text)
            val numbers = text.substring(0, string?.range?.first ?: text.length)
            val rest = text.substring(numbers.length)
            val isKey = string != null && string.groupValues[1].isNotEmpty()
            return jsonNumber.replace(numbers, "\"$MASK\"") +
                if (string == null || isKey) rest else "\"$MASK\"" + rest.substring(string.value.length)
        }

        private fun continueRawInput(text: String): String = when {
            stackFrame.containsMatchIn(text) -> {
                inRawInput = false
                text
            }
            exceptionLine.containsMatchIn(text) -> {
                inRawInput = true
                exceptionLine.replace(text) { it.groupValues[1] + ":" + REDACTED_TAIL }
            }
            inRawInput -> lineText.replace(text, MASK)
            else -> text
        }
    }

    /**
     * The HTTP logger every client in the app uses: one policy (rule 6.10).
     *
     * A call logs its method, the server's scheme and host, and the status and time, or the
     * failure's type. Never a path, query, header, body or the server's reason phrase.
     *
     * Full bodies only in a debug build ([debugBuild]) for a caller that passes [fullDetail],
     * because it talks to a service's test backend on a test network ([LogPrivacy.fullDetail]);
     * or when a developer sets `httpBodyLogging=true` in local.properties ([developerOverride],
     * debug builds only). With the override alone, which may be mainnet, [redact] masks everything
     * private; on a test backend it masks credentials only.
     *
     * [sink] is the caller's slf4j logger, so every client writes to both wallet.log and logcat.
     */
    @JvmStatic
    @JvmOverloads
    fun httpLoggingInterceptor(
        fullDetail: Boolean,
        debugBuild: Boolean = BuildConfig.DEBUG,
        developerOverride: Boolean = BuildConfig.HTTP_BODY_LOGGING,
        sink: HttpLoggingInterceptor.Logger
    ): Interceptor {
        val testBackend = fullDetail && debugBuild
        if (!testBackend && !developerOverride) {
            return HostAndResultLogger(sink)
        }
        return HttpLoggingInterceptor { message ->
            sink.log(redact(message, credentialsOnly = testBackend))
        }.apply {
            level = HttpLoggingInterceptor.Level.BODY
            SECRET_HEADERS.forEach { redactHeader(it) }
        }
    }

    /** Logs the server and the outcome of each call, nothing else. */
    private class HostAndResultLogger(private val sink: HttpLoggingInterceptor.Logger) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val call = "${request.method} ${request.url.scheme}://${request.url.host}"
            sink.log("--> $call")
            val start = System.nanoTime()
            fun elapsed() = "${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)}ms"
            val response = try {
                chain.proceed(request)
            } catch (e: Exception) {
                sink.log("<-- FAILED $call (${elapsed()}): ${e.javaClass.simpleName}")
                throw e
            }
            sink.log("<-- ${response.code} $call (${elapsed()})")
            return response
        }
    }
}
