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

package de.schildbach.wallet.service.platform.sdk

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.bitcoinj.params.BinTangDevNetParams
import org.bitcoinj.params.DevNetParams
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.OuzoDevNetParams
import org.bitcoinj.params.TestNet3Params
import org.dashfoundation.dashsdk.Network
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SdkNetworkSettingsTest {
    @Test
    fun sdkAndSpvUseIndependentInputsOnEachNamedDevnet() = runBlocking {
        val ouzo = OuzoDevNetParams.get()
        val bintang = BinTangDevNetParams.get()
        assertNotEquals(sdkSpvDirectory(ouzo), sdkSpvDirectory(bintang))
        for (params in listOf(ouzo, bintang)) {
            val name = params.devNetName.removePrefix("devnet-")
            val base = "https://quorums.example/$name"
            val settings = sdkNetworkSettings(params, " $base/// ", 12, 8)
            val sdk = mockk<Sdk>(relaxUnitFun = true)
            val manager = mockk<PlatformWalletManager>(relaxUnitFun = true)
            var discoveries = 0
            assertSame(sdk, settings.createSdk { config ->
                assertEquals(Network.DEVNET, config.network)
                assertEquals(base, config.quorumUrl)
                assertNull(config.dapiAddresses)
                discoveries++
                sdk
            })
            coVerify(exactly = 1) { sdk.setQuorumMode(Sdk.QuorumMode.SPV) }

            // The service may be unreachable after creation. Neither start needs to rediscover it.
            repeat(2) { settings.startSpv(manager, "chain") }
            assertEquals(1, discoveries)
            coVerify(exactly = 2) {
                manager.startSpv(
                    dataDir = "chain",
                    peers = match { peers -> params.defaultMasternodeList.all { "$it:${params.port}" in peers } },
                    restrictToConfiguredPeers = true,
                    devnetName = name,
                    llmqDevnetSize = 12,
                    llmqDevnetThreshold = 8
                )
            }
        }
    }

    @Test
    fun differentDevnetsHealthyEndpointCannotChooseCorePeersOrSupplyProofKeys() = runBlocking {
        val selected = OuzoDevNetParams.get()
        val settings = sdkNetworkSettings(selected, "https://quorums.bintang.example")
        val sdk = mockk<Sdk>(relaxUnitFun = true)
        val started = settings.createSdk { sdk }
        coVerify { started.setQuorumMode(Sdk.QuorumMode.SPV) }
        val devnet = settings.devnet!!
        assertEquals("ouzo", devnet.name)
        assertTrue(devnet.peers.contains("${selected.defaultMasternodeList.first()}:${selected.port}"))
        assertTrue(devnet.peers.none { it.substringBefore(':') in BinTangDevNetParams.get().defaultMasternodeList })
    }

    @Test
    fun inabilityToDisableTrustedFallbackClosesTheSdkAndFailsStartup() {
        val settings = sdkNetworkSettings(OuzoDevNetParams.get(), "https://quorums.example")
        val sdk = mockk<Sdk>(relaxUnitFun = true)
        coEvery { sdk.setQuorumMode(Sdk.QuorumMode.SPV) } throws IllegalStateException("unavailable")
        assertThrows(IllegalStateException::class.java) { runBlocking { settings.createSdk { sdk } } }
        verify(exactly = 1) { sdk.close() }
    }

    @Test
    fun invalidEndpointsAndOutOfRangeQuorumOverridesAreRejected() {
        val params = OuzoDevNetParams.get()
        for (url in listOf(null, "", "quorums.example", "http://quorums.example", "https://user@host",
            "https://host?x", "https://host#x", "https://host:0", "https://host:65536")) {
            assertThrows(SdkDevnetConfigurationException::class.java) { sdkNetworkSettings(params, url) }
        }
        for ((size, threshold) in listOf(12 to 0, 0 to 2, 5 to 6, -1 to -1, 65536 to 1)) {
            assertThrows(SdkDevnetConfigurationException::class.java) {
                sdkNetworkSettings(params, "https://quorums.example", size, threshold)
            }
        }
    }

    @Test
    fun numericCoreSeedsUseTheSelectedPortAndHostnameOnlySeedsFailClosed() {
        val params = mockk<DevNetParams> {
            every { id } returns "devnet.example"
            every { devNetName } returns "devnet-example"
            every { defaultMasternodeList } returns emptyArray()
            every { defaultHPMasternodeList } returns emptyArray()
            every { dnsSeeds } returns arrayOf("seed.example")
            every { port } returns 23000
        }
        val endpoint = "https://quorums.example"
        assertThrows(SdkDevnetConfigurationException::class.java) { sdkNetworkSettings(params, endpoint) }
        every { params.dnsSeeds } returns arrayOf("seed.example", "192.0.2.1", "2001:db8::1")
        val devnet = sdkNetworkSettings(params, endpoint).devnet!!
        assertEquals(listOf("192.0.2.1:23000", "[2001:db8::1]:23000"), devnet.peers)
        assertEquals(0, devnet.llmqSize)
        assertEquals(0, devnet.llmqThreshold)
    }

    @Test
    fun broadcastRelayIsOptInAndTestnetOnly() {
        val testnet = TestNet3Params.get()
        assertNull(sdkNetworkSettings(testnet, null).config.dapiAddresses)
        val relay = sdkNetworkSettings(testnet, null, txMetadataBroadcastTest = true)
        assertEquals("http://127.0.0.1:18443", relay.config.dapiAddresses)
        assertTrue(relay.config.useDockerSetup)
        assertNull(sdkNetworkSettings(MainNetParams.get(), null, txMetadataBroadcastTest = true).config.dapiAddresses)
        val url = "https://quorums.example"
        val devnet = sdkNetworkSettings(OuzoDevNetParams.get(), url, txMetadataBroadcastTest = true)
        assertEquals(url, devnet.config.quorumUrl)
        assertNull(devnet.config.dapiAddresses)
    }

    @Test
    fun mainnetIgnoresDevnetOnlyInputsAndKeepsDefaultQuorumRouting() = runBlocking {
        val settings = sdkNetworkSettings(MainNetParams.get(), "http://ignored", 12, 0)
        assertEquals(Network.MAINNET, settings.config.network)
        assertNull(settings.config.quorumUrl)
        assertNull(settings.devnet)
        val sdk = mockk<Sdk>()
        settings.createSdk { sdk }
        coVerify(exactly = 0) { sdk.setQuorumMode(any()) }
    }
}
