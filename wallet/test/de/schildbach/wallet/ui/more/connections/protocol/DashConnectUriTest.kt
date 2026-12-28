/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections.protocol

import com.google.gson.JsonParser
import de.schildbach.wallet.ui.more.connections.ConnectVectors
import org.bitcoinj.core.Utils
import org.junit.Assert.*
import org.junit.Test

/**
 * Only `dashpay://connect` is answered. `dash-key:` and `dash-st:` are refused by their scheme
 * alone (ADR-0080): there is no parser for either any more.
 */
class DashConnectUriTest {
    private val fixture = JsonParser.parseReader(javaClass.getResourceAsStream("/app-connect-vectors.json")!!.reader())
        .asJsonObject.getAsJsonObject("request")
    private fun payload() = Utils.HEX.decode(fixture["bytes"].asString)
    private fun uri(bytes: ByteArray = payload(), network: String = "d") = ConnectVectors.connectUri(bytes, network)

    @Test fun publishedV2FixtureParses() {
        val request = DashConnectUri.parseRequest(ConnectVectors.requestUri)
        assertEquals("Yappr", request.label)
        assertEquals(DashConnectNetwork.DEVNET, request.network)
        assertEquals(33, request.appEphemeralPubKey.size)
        assertEquals(32, request.contractId.size)
        assertTrue(KeyExchangeCrypto.isValidCompressedPoint(request.appEphemeralPubKey))
        assertArrayEquals(payload(), request.requireAppConnect().bytes)
    }

    @Test fun v2ParsesAllNetworkCodes() {
        DashConnectNetwork.entries.forEach { network ->
            assertEquals(network, DashConnectUri.parseRequest(uri(network = network.code)).network)
        }
    }

    @Test fun legacyCodesAreRefusedWithoutBeingParsed() {
        // The published dash-key: vector and a v1 Yappr code: both carry valid bodies, neither is read.
        for (legacy in listOf(fixture["uri"].asString,
            "dash-key:3pYF4Tv365PGzvLukfiqx44ZinzxvhwjF2nmwgxDu7GXQpsoH7V9VLi5u8fWKMCxVnuERp47QVLoceh4KvPU9a1Xs7PgAGMjeJmcGHyHQY7yry?n=t&v=1",
            "DASH-KEY:abc?n=d&v=2", "dash-st:2?n=d&v=1", "Dash-St:xyz")) {
            assertTrue(legacy, DashConnectUri.isLegacyUri(legacy))
            val error = assertThrows(DashConnectUriException::class.java) { DashConnectUri.parseRequest(legacy) }
            assertEquals("Not a DashConnect QR code", error.message)
            assertNull(error.cause)
        }
    }

    @Test fun legacyPayloadCannotBeRelabeledAsV2() {
        val bytes = payload().copyOfRange(0, 72).also { it[0] = 1 }
        assertThrows(DashConnectUriException::class.java) { DashConnectUri.parseRequest(uri(bytes)) }
    }

    @Test fun rejectsMalformedV2Payloads() {
        val original = payload()
        for (bytes in listOf(
            ByteArray(10) { 2 }, original.copyOf().also { it[0] = 3 },
            original.copyOf().also { it[66] = 65 }, original.copyOf().also { it[1] = 0 }, original.copyOfRange(0, 68)
        )) {
            assertThrows(DashConnectUriException::class.java) { DashConnectUri.parseRequest(uri(bytes)) }
        }
    }

    @Test fun schemeDetectionDoesNotClaimSupport() {
        assertTrue(DashConnectUri.isConnectUri("dash-key:abc?n=t&v=1"))
        assertTrue(DashConnectUri.isConnectUri("dash-st:2?n=d&v=1"))
        assertTrue(DashConnectUri.isConnectUri(uri()))
        assertFalse(DashConnectUri.isLegacyUri(uri()))
        assertFalse(DashConnectUri.isConnectUri("dash:XyZ?amount=1"))
    }
}
