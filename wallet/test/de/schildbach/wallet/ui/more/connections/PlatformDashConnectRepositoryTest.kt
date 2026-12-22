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

package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUriException
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Base58
import org.bitcoinj.core.ECKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.math.BigInteger

/**
 * Repository-level tests for the parts of [PlatformDashConnectRepository] above the SDK (a fake
 * [ConnectPlatform]): QR classification, network gating and the protocol-version gate.
 */
class PlatformDashConnectRepositoryTest {

    /** The SDK's protocol-version read, swappable mid-test. */
    private var readVersion: suspend () -> Int? = { ConnectAvailability.MIN_PROTOCOL_VERSION }
    private val fake = FakeConnectPlatform(identityId = id32(7))
    private val platform = object : ConnectPlatform by fake {
        override suspend fun protocolVersion(): Int? = readVersion()
    }
    private val walletData = mockk<WalletData>(relaxed = true)
    private val identityRepository = mockk<IdentityRepository>(relaxed = true)
    private val config = mockk<DashConnectConfig>(relaxed = true)

    private val repository = PlatformDashConnectRepository(platform, walletData, identityRepository, config)

    private val originalSupportsPlatform = Constants.SUPPORTS_PLATFORM

    @Before
    fun setup() {
        // Platform support depends on the device ABI, which a plain JVM test does not report.
        Constants.SUPPORTS_PLATFORM = true
        ConnectAvailability.resetForTest()
        ConnectAvailability.setCutoverForTest(true)
        every { identityRepository.blockchainIdentity?.uniqueIdString } returns Base58.encode(id32(7))
    }

    @After
    fun teardown() {
        Constants.SUPPORTS_PLATFORM = originalSupportsPlatform
        ConnectAvailability.resetForTest()
    }

    private fun appPublicKey(): ByteArray =
        ECKey.fromPrivate(BigInteger(1, ByteArray(32) { 0x01 }), true).pubKey

    private fun testnetBody(): ByteArray {
        val payload = ByteArray(67)
        payload[0] = 0x02
        System.arraycopy(appPublicKey(), 0, payload, 1, 33)
        System.arraycopy(ByteArray(32) { 0xcd.toByte() }, 0, payload, 34, 32)
        payload[66] = 0 // empty label
        val grant = byteArrayOf(0, 2) + ByteArray(32) { 0xcd.toByte() } + ByteArray(16)
        val createdAt = java.nio.ByteBuffer.allocate(8).putLong(System.currentTimeMillis()).array()
        return payload + byteArrayOf(2, grant.size.toByte()) + grant + byteArrayOf(6, 8) + createdAt
    }

    @Test
    fun parseQr_refusesDashKeyCodes() {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        val error = assertThrows(DashConnectUriException::class.java) {
            runBlocking { repository.parseQr("dash-key:${Base58.encode(testnetBody())}?n=t&v=2") }
        }
        assertEquals("Not a DashConnect QR code", error.message)
    }

    private fun testnetConnectUri(network: String = "t"): String = ConnectVectors.connectUri(testnetBody(), network)

    @Test
    fun parseQr_acceptsDashPayConnectCarrier_onTestnet() = runBlocking {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        val result = repository.parseQr(testnetConnectUri())
        assertEquals("cd".repeat(32), org.bitcoinj.core.Utils.HEX.encode(result.request.contractId))
    }

    @Test
    fun parseQr_rejectsDashPayConnectCarrierForAnotherNetwork() {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        val error = assertThrows(DashConnectUriException::class.java) {
            runBlocking { repository.parseQr(testnetConnectUri("m")) }
        }
        assertEquals("QR network does not match wallet network", error.message)
    }

    @Test
    fun parseQr_reportsUnknownDashPayVerbAsNeedingNewerWallet() {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        val error = assertThrows(DashConnectUriException::class.java) {
            runBlocking { repository.parseQr("dashpay://sign?v=2&n=t&exp=1&st=AAAA") }
        }
        assertEquals(DashConnectUri.NEEDS_NEWER_WALLET_ERROR, error.message)
    }

    @Test
    fun parseQr_rejectsMainnetQrOnTestnet() = runBlocking {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        val mainnetUri = testnetConnectUri("m")
        val error = assertThrows(DashConnectUriException::class.java) {
            runBlocking { repository.parseQr(mainnetUri) }
        }
        assertEquals("QR network does not match wallet network", error.message)
        Unit
    }

    @Test
    fun parseQr_acceptsMainnetQrOnMainnet() = runBlocking {
        val network = Constants.NETWORK_PARAMETERS
        val original = network.id
        org.robolectric.util.ReflectionHelpers.setField(network, "id", org.bitcoinj.core.NetworkParameters.ID_MAINNET)
        try {
            val result = repository.parseQr(testnetConnectUri("m"))
            assertEquals("cd".repeat(32), org.bitcoinj.core.Utils.HEX.encode(result.request.contractId))
            val error = assertThrows(DashConnectUriException::class.java) {
                runBlocking { repository.parseQr(testnetConnectUri()) }
            }
            assertEquals("QR network does not match wallet network", error.message)
        } finally {
            org.robolectric.util.ReflectionHelpers.setField(network, "id", original)
        }
    }

    @Test
    fun isAvailable_readsTheVersionForAWalletWithoutAUsername() {
        assumeTrue(ConnectAvailability.isSupported)
        // A wallet without a username still needs the answer, to reach Connections and create one.
        every { identityRepository.blockchainIdentity } returns null
        assertEquals(true, runBlocking { repository.isAvailable() })
    }

    private fun assertOverlappingProbeAnswersWithTheNewestVersion(olderResult: Int?) = runBlocking {
        assumeTrue(ConnectAvailability.isSupported)
        // An older probe finishes after a newer one has read 14.
        val olderRead = CompletableDeferred<Int?>()
        readVersion = { olderRead.await() }
        val older = async(Dispatchers.Unconfined) { repository.isAvailable() }
        readVersion = { ConnectAvailability.MIN_PROTOCOL_VERSION }
        assertEquals(true, repository.isAvailable())
        olderRead.complete(olderResult)
        assertEquals(true, older.await())
    }

    @Test
    fun isAvailable_answersWithTheNewestVersionWhenAnOlderProbeReadsLess() =
        assertOverlappingProbeAnswersWithTheNewestVersion(olderResult = 13)

    @Test
    fun isAvailable_answersWithTheNewestVersionWhenAnOlderProbeFails() =
        assertOverlappingProbeAnswersWithTheNewestVersion(olderResult = null)

    @Test
    fun parseQr_refusesWhilePlatformIsBelowProtocol14() {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        readVersion = { 13 }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.parseQr(testnetConnectUri()) }
        }
        assertEquals("DashConnect requires Platform protocol version 14", error.message)
    }

    @Test
    fun parseQr_asksToRetryWhenThePlatformVersionCannotBeRead() {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        // The network did not answer, so the SDK's starting version was never confirmed.
        readVersion = { null }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.parseQr(testnetConnectUri()) }
        }
        assertEquals(ConnectAvailability.VERSION_UNKNOWN_ERROR, error.message)
    }

    @Test
    fun parseQr_refusedBeforeTheCutover() {
        ConnectAvailability.setCutoverForTest(false)
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { repository.parseQr(testnetConnectUri()) }
        }
        assertEquals(ConnectAvailability.VERSION_TOO_OLD_ERROR, error.message)
    }

    @Test
    fun resolveWalletUsername_readsTheSdkDpnsName() = runBlocking {
        fake.username = "John.Doe"
        assertEquals("John.Doe", repository.resolveWalletUsername())
        every { identityRepository.blockchainIdentity } returns null
        assertEquals(null, repository.resolveWalletUsername())
    }

    @Test
    fun parseQr_rejectsNonDashConnectContent() = runBlocking {
        assumeTrue("testnet-only feature", Constants.IS_TESTNET_BUILD)
        val error = assertThrows(DashConnectUriException::class.java) {
            runBlocking { repository.parseQr("https://example.com/private?token=sensitive-qr-value") }
        }
        assertEquals("Not a DashConnect QR code", error.message)
        assertEquals(null, error.cause)
        Unit
    }
}
