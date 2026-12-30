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

import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class DashPaySignUriTest {
    private val vector = JsonParser.parseReader(
        javaClass.getResourceAsStream("/app-connect-sign-vectors.json")!!.reader()
    ).asJsonObject["sign"].asJsonObject
    private val inputs = vector["inputs"].asJsonObject
    private val vectorUri = vector["uri"].asString
    private val app = inputs["appId"].asString

    private fun String.hex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun parse(uri: String, origin: SignOrigin = SignOrigin.LINK) = DashPaySignUri.parse(uri, origin)
    private fun refused(uri: String, origin: SignOrigin = SignOrigin.LINK) =
        assertThrows(uri.take(120), SignUriException::class.java) { parse(uri, origin) }

    private fun link(
        v: String? = "2",
        n: String? = "t",
        exp: String? = "1798761600",
        st: String? = "BgAS",
        extra: String = ""
    ) = "dashpay://sign?" + listOfNotNull(
        v?.let { "v=$it" },
        n?.let { "n=$it" },
        exp?.let { "exp=$it" },
        st?.let { "st=$it" }
    ).joinToString("&") + extra

    @Test
    fun `the vector link parses to its inputs`() {
        val request = parse(vectorUri)
        assertEquals(DashConnectNetwork.TESTNET, request.network)
        assertEquals(inputs["expiresAt"].asLong, request.expiresAt)
        assertArrayEquals(vector["transition"].asString.hex(), request.transition)
        assertEquals(app, request.appId)
        assertEquals("yap.pr", request.returnLink!!.host)
        assertEquals(
            "${inputs["callbackUrl"].asString}&ac=ok",
            request.returnLink!!.withStatus(SignStatus.OK)
        )
    }

    /** These links are well formed: the SDK refuses their contents, from exactly the bytes in the link. */
    @Test
    fun `every refusal vector reaches the SDK byte for byte`() {
        val refusals = vector["refusals"].asJsonArray.map { it.asJsonObject }
        assertEquals(6, refusals.size)
        refusals.forEach { refusal ->
            val bytes = refusal["transition"].asString.hex()
            assertArrayEquals(refusal["name"].asString, bytes, parse(link(st = encode(bytes))).transition)
        }
    }

    @Test
    fun `scheme and host ignore case and a trailing slash is allowed`() {
        listOf("DASHPAY://SIGN", "DashPay://Sign/", "dashpay://sign/").forEach { start ->
            val uri = start + vectorUri.substring("dashpay://sign".length)
            assertTrue(start, DashPaySignUri.isSignUri(uri))
            assertEquals(app, parse(uri).appId)
        }
        listOf("dashpay://signx?v=2", "dashpay://connect?v=2", "dashpay://invite?du=a", "dash-key:abc", "dash:X", "")
            .forEach { assertFalse(it, DashPaySignUri.isSignUri(it)) }
        refused("dashpay://sign/path?" + vectorUri.substringAfter('?'))
        refused("dashpay://sign")
        refused("$vectorUri#fragment")
    }

    @Test
    fun `missing and malformed parameters are invalid`() {
        listOf(
            link(v = null), link(n = null), link(exp = null), link(st = null), link(st = ""),
            link(n = "x"), link(n = "T"), link(n = ""),
            link(exp = "0x10"), link(exp = "-5"), link(exp = "1.5"), link(exp = ""), link(exp = "999999999999"),
            link(exp = "%2B5"), link(exp = "\u0661\u0662"),
            link(st = "BgAS="), link(st = "Bg+S"), link(st = "Bg/S"), link(st = "BgASA"), link(st = "BgASBh"),
            link(extra = "&app=notbase58"), link(extra = "&app="), link(extra = "&app=${app.dropLast(2)}"),
            link(extra = "&cb=http%3A%2F%2Fa.example"), link(extra = "&cb=%ZZ"), link(extra = "&cb=%C3%28")
        ).forEach { assertEquals(it, SignStatus.INVALID, refused(it).status) }
    }

    @Test
    fun `another version is unsupported and still offers its valid return link`() {
        val error = refused(link(v = "3", extra = "&cb=https%3A%2F%2Fa.example%2F"))
        assertEquals(SignStatus.UNSUPPORTED, error.status)
        assertEquals("https://a.example/?ac=unsupported", error.returnLink!!.withStatus(error.status))
        assertNull(refused(link(v = "3", extra = "&cb=javascript%3Aalert(1)")).returnLink)
    }

    @Test
    fun `unknown parameters are ignored and repeated known ones are refused`() {
        assertNull(parse(link(extra = "&x=1&x=2&utm=%F0%9F%98%80&bad=%")).appId)
        listOf("&v=2", "&n=t", "&exp=1", "&st=AA", "&app=$app&app=$app", "&%6E=m").forEach {
            assertEquals(it, SignStatus.INVALID, refused(link(extra = it)).status)
        }
    }

    @Test
    fun `an error never quotes the link`() {
        val error = refused(link(extra = "&cb=http%3A%2F%2Fsecret.example%2F%3Ftoken%3Dabc"))
        assertFalse(error.message!!.contains("secret"))
        assertFalse(parse(vectorUri).toString().contains(app))
        assertEquals("ReturnLink(yap.pr)", parse(vectorUri).returnLink.toString())
    }

    @Test
    fun `size caps depend on how the request arrived`() {
        fun sized(bytes: Int) = link(extra = "&x=").let { it + "a".repeat(bytes - it.length) }
        assertNotNull(parse(sized(8 * 1024), SignOrigin.SCANNER))
        refused(sized(8 * 1024 + 1), SignOrigin.SCANNER)
        assertNotNull(parse(sized(8 * 1024 + 1), SignOrigin.LINK))
        assertNotNull(parse(sized(28 * 1024), SignOrigin.LINK))
        refused(sized(28 * 1024 + 1), SignOrigin.LINK)
        // Bytes, not characters: this is one character per two bytes.
        refused(link(extra = "&x=" + "\u00e9".repeat(4 * 1024)), SignOrigin.SCANNER)
    }

    @Test
    fun `the transition may be at most 20410 bytes`() {
        assertEquals(20_410, parse(link(st = encode(ByteArray(20_410)))).transition.size)
        refused(link(st = encode(ByteArray(20_411))))
    }

    @Test
    fun `the expiry window is judged by the device clock`() {
        val request = parse(link(exp = "2000000000"))
        fun at(seconds: Long, millis: Long = 0) = request.freshness(seconds * 1000 + millis)
        assertEquals(SignFreshness.FRESH, at(1_999_999_999, 999))
        assertEquals(SignFreshness.EXPIRED, at(2_000_000_000))
        assertEquals(SignFreshness.EXPIRED, at(2_000_000_001))
        assertEquals(SignFreshness.FRESH, at(2_000_000_000 - 3720))
        assertEquals(SignFreshness.TOO_FAR_AHEAD, at(2_000_000_000 - 3721))
        assertEquals(SignFreshness.EXPIRED, parse(link(exp = "0")).freshness(0))
    }

    @Test
    fun `return links must be plain https addresses`() {
        listOf(
            "http://a.example/", "HTTPS://a.example/", "https:/a.example", "https://", "https:///x",
            "https://a@b.example/",
            "https://a.example\\@b.example/", "https://a.example:0/", "https://a.example:99999/", "https://a.example:/",
            "https://a..example/", "https://-a.example/", "https://A.example/", "https://127.0.0.1/", "https://[::1]/",
            "https://a.example/\u202e", "https://a.example/ b", "https://a.example/\n", "https://ex\u00e4mple.org/",
            "javascript:alert(1)", "https://a.example/" + "x".repeat(512)
        ).forEach { assertNull(it, ReturnLink.parse(it)) }
        assertEquals("a.example", ReturnLink.parse("https://a.example:8443/x?y=1")!!.host)
    }

    @Test
    fun `the status is the last query parameter and comes before the fragment`() {
        fun returned(url: String) = ReturnLink.parse(url)!!.withStatus(SignStatus.DECLINED)
        assertEquals("https://a.example?ac=declined", returned("https://a.example"))
        assertEquals("https://a.example/p?ac=declined", returned("https://a.example/p?"))
        assertEquals("https://a.example/?ac=ok&ac=declined#f?x", returned("https://a.example/?ac=ok#f?x"))
        assertEquals("https://a.example/?a=1&ac=declined", returned("https://a.example/?a=1&"))
        assertEquals("https://a.example/?t=a%2Bb+c%20d&ac=declined", returned("https://a.example/?t=a%2Bb+c%20d"))
    }
}
