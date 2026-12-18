/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections.protocol

import com.google.gson.JsonParser
import org.bitcoinj.core.Base58
import org.bitcoinj.core.Utils
import org.junit.Assert.*
import org.junit.Test

class DashConnectUriTest {
    private val fixture = JsonParser.parseReader(javaClass.getResourceAsStream("/app-connect-vectors.json")!!.reader())
        .asJsonObject.getAsJsonObject("request")
    private fun payload() = Utils.HEX.decode(fixture["bytes"].asString)

    private fun refusesAsLegacy(uri: String) {
        assertTrue(uri, DashConnectUri.isLegacyUri(uri))
        assertTrue(uri, DashConnectUri.isConnectUri(uri))
        val error = assertThrows(uri.take(80), DashConnectUriException::class.java) { DashConnectUri.parseRequest(uri) }
        assertEquals(DashConnectUri.LEGACY_CODE_ERROR, error.message)
        assertNull(error.cause)
    }

    @Test fun publishedV2FixtureParses() {
        val request = parseVectorRequest(fixture["uri"].asString)
        assertEquals("Yappr", request.label)
        assertEquals(DashConnectNetwork.DEVNET, request.network)
        assertEquals(33, request.appEphemeralPubKey.size)
        assertEquals(32, request.contractId.size)
        assertTrue(KeyExchangeCrypto.isValidCompressedPoint(request.appEphemeralPubKey))
        assertArrayEquals(payload(), request.requireAppConnect().bytes)
    }

    @Test fun v2ParsesAllNetworkCodes() {
        DashConnectNetwork.entries.forEach { network ->
            assertEquals(network, DashConnectUri.parseRequest(connectUri(payload(), network.code)).network)
        }
    }

    @Test fun legacyPayloadCannotBeRelabeledAsV2() {
        val bytes = payload().copyOfRange(0, 72).also { it[0] = 1 }
        assertThrows(DashConnectUriException::class.java) { DashConnectUri.parseRequest(connectUri(bytes)) }
    }

    @Test fun rejectsMalformedV2Payloads() {
        val original = payload()
        for (bytes in listOf(
            ByteArray(10) { 2 }, original.copyOf().also { it[0] = 3 },
            original.copyOf().also { it[66] = 65 }, original.copyOf().also { it[1] = 0 }, original.copyOfRange(0, 68)
        )) {
            assertThrows(DashConnectUriException::class.java) { DashConnectUri.parseRequest(connectUri(bytes)) }
        }
    }

    /** The App Connect DIP forbids both schemes on mainnet; the wallet refuses them on every network. */
    @Test fun dashKeyIsRefusedOnEveryNetworkAndVersion() {
        val body = Base58.encode(payload())
        refusesAsLegacy(fixture["uri"].asString)
        for (network in listOf("m", "t", "d", "x", "")) {
            for (version in listOf("1", "2", "3", "")) refusesAsLegacy("dash-key:$body?n=$network&v=$version")
        }
        refusesAsLegacy("dash-key:3pYF4Tv365PGzvLukfiqx44ZinzxvhwjF2nmwgxDu7GXQpsoH7V9VLi5u8fWKMCxVnuERp4" +
            "7QVLoceh4KvPU9a1Xs7PgAGMjeJmcGHyHQY7yry?n=t&v=1")
    }

    @Test fun dashStIsRefusedOnEveryNetworkAndVersion() {
        for (network in listOf("m", "t", "d")) {
            for (version in listOf("1", "2")) refusesAsLegacy("dash-st:2?n=$network&v=$version")
        }
    }

    @Test fun legacyCodesAreRefusedByTheirSchemeAlone() {
        val body = Base58.encode(payload())
        for (uri in listOf(
            "dash-key:", "dash-st:", "dash-key:0OIl?n=d&v=2", "dash-key://$body?n=d&v=2", "dash-key:$body",
            "dash-st:${"1".repeat(6000)}?n=d&v=1", "dash-key:$body?n=d&v=2#fragment",
            "DASH-KEY:$body?n=m&v=2", "Dash-Key:$body?n=t&v=2", "DASH-ST:2?n=m&v=1", "dAsH-sT:2?n=d&v=1"
        )) {
            refusesAsLegacy(uri)
        }
    }

    @Test fun legacyRefusalNeverQuotesTheCode() {
        val secret = "private-label-callback-secret"
        for (uri in listOf("dash-key:$secret?n=m&v=2&cb=https%3A%2F%2Fyap.pr%2F$secret", "dash-st:$secret?n=t&v=1")) {
            val error = assertThrows(DashConnectUriException::class.java) { DashConnectUri.parseRequest(uri) }
            assertFalse(error.stackTraceToString().contains(secret))
        }
    }

    @Test fun onlyTheExactLegacySchemesAreLegacy() {
        for (uri in listOf(
            "dash-key", "dash-st", "dash-keys:abc", "dash-sta:abc", "xdash-key:abc", " dash-key:abc",
            "dash-Key:abc", // Kelvin sign: not an ASCII letter, so not folded to 'k'
            "dash:XyAddress", "dashpay://connect?v=2&n=d&r=AA", "https://example.org"
        )) {
            assertFalse(uri, DashConnectUri.isLegacyUri(uri))
        }
        assertFalse(DashConnectUri.isConnectUri("dash:XyAddress"))
        assertFalse(DashConnectUri.isConnectUri("https://example.org"))
        assertTrue(DashConnectUri.isConnectUri(connectUri(payload())))
    }
}
