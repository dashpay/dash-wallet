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

package de.schildbach.wallet.ui.more.connections.protocol

import org.bitcoinj.core.Base58
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/** How a `dashpay://sign` request reached the wallet. It sets the size cap and whether a return link may be offered. */
enum class SignOrigin(val maxUriBytes: Int) {
    /** Read by one of the wallet's own scanners. */
    SCANNER(8 * 1024),

    /** Delivered by the operating system: a tapped link or a system camera scan. */
    LINK(28 * 1024)
}

/** The `ac` value of a return link (App Connect DIP, "Status Codes"). */
enum class SignStatus(val code: String) {
    OK("ok"),
    PENDING("pending"),
    DECLINED("declined"),
    STALE("stale"),
    UNSUPPORTED("unsupported"),
    INVALID("invalid"),
    FAILED("failed")
}

/**
 * The return link [url] with `ac=<status>` added to its query, before any fragment. Everything else stays
 * byte for byte as the app wrote it, and `ac` comes last because the last one counts.
 */
internal fun withCallbackStatus(url: String, status: String): String {
    val base = url.substringBefore('#')
    val fragment = url.substring(base.length)
    val separator = when {
        '?' !in base -> "?"
        base.endsWith("?") || base.endsWith("&") -> ""
        else -> "&"
    }
    return "$base${separator}ac=$status$fragment"
}

/** A validated `cb` return link: an absolute `https` URL whose [host] is the one a browser opens. */
class ReturnLink private constructor(private val url: String, val host: String) {

    fun withStatus(status: SignStatus): String = withCallbackStatus(url, status.code)

    override fun equals(other: Any?): Boolean = other is ReturnLink && other.url == url
    override fun hashCode(): Int = url.hashCode()

    /** The query can carry the app's own token, so only the host is ever printed. */
    override fun toString(): String = "ReturnLink($host)"

    companion object {
        private const val SCHEME = "https://"
        private const val MAX_CHARS = 512
        private val HOST_LABEL = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")

        /** The validated [value], or null when it breaks a rule of the DIP's "Return Link". */
        fun parse(value: String): ReturnLink? {
            if (value.length > MAX_CHARS || !value.startsWith(SCHEME)) return null
            // A browser reads a backslash as a slash and drops whitespace, so either could move the host.
            if (value.any { it <= ' ' || it == '\\' || it > '~' }) return null
            val authority = value.substring(SCHEME.length).takeWhile { it != '/' && it != '?' && it != '#' }
            if ('@' in authority) return null
            val host = authority.substringBefore(':')
            if (':' in authority) {
                val port = authority.substringAfter(':')
                if (port.length !in 1..5 || port.any { it !in '0'..'9' } || port.toInt() !in 1..65_535) return null
            }
            val labels = host.split('.')
            if (host.length > 253 || labels.any { it.length > 63 || !HOST_LABEL.matches(it) }) return null
            if (labels.last().first() !in 'a'..'z') return null
            return ReturnLink(value, host)
        }
    }
}

/** A well-formed `dashpay://sign` request. Nothing in it is trusted, and [transition] is not decoded yet. */
class SignRequest(
    val network: DashConnectNetwork,
    /** Unix seconds after which the wallet no longer signs. */
    val expiresAt: Long,
    val transition: ByteArray,
    /** Base58 app id, claimed by the request. */
    val appId: String?,
    val returnLink: ReturnLink?
) {
    /** The DIP's window: in the future, and at most one hour plus two minutes ahead, by the device clock. */
    fun freshness(nowMillis: Long): SignFreshness {
        val now = Math.floorDiv(nowMillis, 1000L)
        return when {
            expiresAt <= now -> SignFreshness.EXPIRED
            expiresAt > now + MAX_SECONDS_AHEAD -> SignFreshness.TOO_FAR_AHEAD
            else -> SignFreshness.FRESH
        }
    }

    override fun toString(): String = "SignRequest(network=$network, bytes=${transition.size})"

    companion object {
        const val MAX_SECONDS_AHEAD = 3600L + 120L
    }
}

enum class SignFreshness { FRESH, EXPIRED, TOO_FAR_AHEAD }

/**
 * A `dashpay://sign` link this wallet refuses. [returnLink] is the link's `cb` when that part was
 * valid on its own. It quotes nothing from the link, because it can be logged.
 */
class SignUriException(
    val status: SignStatus,
    message: String,
    val returnLink: ReturnLink? = null
) : Exception(message)

/** Parser for `dashpay://sign` (App Connect DIP, "sign URI"). Pure and Android-free. */
object DashPaySignUri {
    const val VERB = "sign"
    private const val VERSION = "2"

    /** The signed transition may have 20,480 bytes, of which this leaves 70 for the signature (DIP-0036). */
    private const val MAX_TRANSITION_BYTES = 20_410
    private const val MAX_TRANSITION_CHARS = (MAX_TRANSITION_BYTES * 4 + 2) / 3
    private const val MAX_EXP_DIGITS = 11
    private const val MAX_ID_CHARS = 45
    private const val ID_BYTES = 32
    private val KNOWN_PARAMS = setOf("v", "n", "exp", "st", "app", "cb")

    /** True for `dashpay://sign...`, comparing scheme and host case-insensitively. */
    fun isSignUri(uri: String): Boolean = DashConnectUri.dashPayVerb(uri) == VERB

    /** @throws SignUriException on any broken rule. */
    fun parse(raw: String, origin: SignOrigin): SignRequest {
        // The raw string, before anything is decoded or trimmed.
        if (raw.length > origin.maxUriBytes || raw.toByteArray(Charsets.UTF_8).size > origin.maxUriBytes) {
            invalid("Request is too large")
        }
        val uri = raw.trim()
        if (!isSignUri(uri)) invalid("Not a sign request")
        val rest = uri.substring(DashConnectUri.DASHPAY_PREFIX.length)
        val queryStart = rest.indexOf('?')
        if ('#' in rest || queryStart < 0) invalid("Malformed link")
        val hostAndPath = rest.substring(0, queryStart).lowercase(Locale.ROOT)
        if (hostAndPath != VERB && hostAndPath != "$VERB/") invalid("Malformed link")

        val query = query(rest.substring(queryStart + 1))
        val callback = query["cb"]
        val returnLink = callback?.let { ReturnLink.parse(it) }

        fun refuse(message: String, status: SignStatus = SignStatus.INVALID): Nothing =
            throw SignUriException(status, message, returnLink)

        val version = query["v"] ?: refuse("Missing version")
        if (version != VERSION) refuse("Unknown version", SignStatus.UNSUPPORTED)
        if (callback != null && returnLink == null) refuse("Invalid return link")
        val network = DashConnectNetwork.fromCode(query["n"]) ?: refuse("Unknown network")
        val exp = query["exp"] ?: refuse("Missing expiry")
        if (exp.length !in 1..MAX_EXP_DIGITS || exp.any { it !in '0'..'9' }) refuse("Invalid expiry")
        val transition = try {
            DashConnectUri.decodeBase64Url(
                query["st"] ?: refuse("Missing transition"),
                MAX_TRANSITION_CHARS,
                MAX_TRANSITION_BYTES
            )
        } catch (e: IllegalArgumentException) {
            refuse("Invalid transition encoding")
        }
        if (transition.isEmpty()) refuse("Missing transition")
        val appId = query["app"]
        if (appId != null && !isId(appId)) refuse("Invalid app id")
        return SignRequest(network, exp.toLong(), transition, appId, returnLink)
    }

    private fun isId(value: String): Boolean = value.length in 1..MAX_ID_CHARS && try {
        Base58.decode(value).size == ID_BYTES
    } catch (e: Exception) {
        false
    }

    /** Splits on `&` and form-decodes; unknown parameters are dropped and a repeated known one is refused. */
    private fun query(raw: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (part in raw.split('&')) {
            val name = formDecode(part.substringBefore('=')) ?: continue
            if (name !in KNOWN_PARAMS) continue
            if (name in result) invalid("Repeated parameter")
            result[name] = formDecode(part.substringAfter('=', "")) ?: invalid("Malformed escape")
        }
        return result
    }

    /** Strict `application/x-www-form-urlencoded` decoding; null for a broken escape or malformed UTF-8. */
    private fun formDecode(value: String): String? {
        val bytes = java.io.ByteArrayOutputStream(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char == '+' -> bytes.write(' '.code)
                char == '%' -> {
                    val high = value.getOrNull(index + 1)?.let(::hexDigit) ?: return null
                    val low = value.getOrNull(index + 2)?.let(::hexDigit) ?: return null
                    bytes.write(high * 16 + low)
                    index += 2
                }
                char.code < 0x80 -> bytes.write(char.code)
                char.isHighSurrogate() && value.getOrNull(index + 1)?.isLowSurrogate() == true -> {
                    bytes.write(value.substring(index, index + 2).toByteArray(Charsets.UTF_8))
                    index++
                }
                char.isSurrogate() -> return null
                else -> bytes.write(char.toString().toByteArray(Charsets.UTF_8))
            }
            index++
        }
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    private fun hexDigit(char: Char): Int? = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> null
    }

    private fun invalid(message: String): Nothing = throw SignUriException(SignStatus.INVALID, message)
}
