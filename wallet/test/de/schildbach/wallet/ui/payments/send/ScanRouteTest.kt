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

package de.schildbach.wallet.ui.payments.send

import de.schildbach.wallet.service.platform.sdk.Bech32m
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.Base58
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanRouteTest {
    private val network = AddressNetwork.DASH_TESTNET
    private val hash20 = ByteArray(20) { (it + 1).toByte() }
    private val coreAddress = Base58.encodeChecked(network.addressHeader, hash20)
    private val mainnetCoreAddress = Base58.encodeChecked(AddressNetwork.DASH_MAINNET.addressHeader, hash20)
    private val platformAddress = requireNotNull(Bech32m.encode("tdash", byteArrayOf(0xb0.toByte()) + hash20))
    private val shieldedAddress =
        requireNotNull(Bech32m.encode("tdash", byteArrayOf(0x10) + ByteArray(43) { (it * 3 + 7).toByte() }))
    private val mainnetShieldedAddress =
        requireNotNull(Bech32m.encode("dash", byteArrayOf(0x10) + ByteArray(43) { (it * 3 + 7).toByte() }))
    private val connect = { input: String -> input.startsWith("dash-key:") }

    // Only an identity ID depends on the mode: Basic mode's External Send refuses a Platform
    // address itself (ExternalSendViewModelTest).
    private val identityId = Base58.encode(ByteArray(32) { (255 - it).toByte() })

    private fun route(input: String, advanced: Boolean = true, supportsConnect: Boolean = true) =
        scanRoute(input, advanced, network, supportsConnect = supportsConnect, isDashConnect = connect)

    @Test
    fun basicMode_anIdentityIdOpensTheContactPaymentFlow() {
        assertEquals(ScanRoute.PayToUser(identityId), route(identityId, advanced = false))
        assertEquals(ScanRoute.ExternalSend(identityId), route(identityId, advanced = true))
    }

    @Test
    fun basicMode_routesEveryOtherScanAsAdvancedMode() {
        for (
            input in listOf(
                coreAddress, platformAddress, shieldedAddress, "dash:$shieldedAddress?amount=1",
                mainnetCoreAddress, "dash-key:abc", "dash:$coreAddress?bt=001122334455", "garbage"
            )
        ) {
            assertEquals(input, route(input, advanced = true), route(input, advanced = false))
        }
    }

    @Test
    fun destinationsOpenExternalSend() {
        for (
            input in listOf(
                coreAddress, "dash:$coreAddress?amount=1", platformAddress, "dash:$platformAddress?amount=1",
                // A username: an external send unless it is a contact who wrote to us (ContactPayeeLookup).
                "dash:$coreAddress?user=alice",
                // A label: the older Send screen never kept it, so the address and amount are paid here.
                "dash:$coreAddress?amount=1&label=Alice",
                shieldedAddress, "dash:$shieldedAddress?amount=1"
            )
        ) {
            assertEquals(input, ScanRoute.ExternalSend(input), route(input))
        }
    }

    @Test
    fun wrongNetworkShowsThatError() {
        for (input in listOf(mainnetShieldedAddress, mainnetCoreAddress, "dash:$mainnetShieldedAddress?amount=1")) {
            assertEquals(input, ScanRoute.WrongNetwork, route(input))
        }
    }

    @Test
    fun everythingElseTakesTheLegacyPath() {
        for (
            input in listOf(
                "dash:$coreAddress?r=https://example.com/invoice", // BIP70
                "dash:$coreAddress?amount=1&bt=001122334455", // a Bluetooth address: only that flow uses it
                "pay:?r=https://example.com/invoice", // AnyPay
                "garbage" // private key / raw tx / unrecognised: StringInputParser decides
            )
        ) {
            assertEquals(input, ScanRoute.Legacy, route(input))
        }
    }

    @Test
    fun dashConnectOpensConnections() {
        assertEquals(ScanRoute.DashConnect("dash-key:abc"), route("dash-key:abc"))
    }

    /**
     * Where DashConnect is off, its codes are refused before the legacy parser, which would take
     * an address embedded in them and open the send screen.
     */
    @Test
    fun dashConnectOff_isRefusedBeforeTheLegacyPath() {
        for (
            input in listOf(
                "dash-key:abc", "dash-key:$coreAddress", "DASH-ST:$coreAddress", "dashpay://connect?k=$coreAddress"
            )
        ) {
            assertEquals(
                input,
                ScanRoute.UnsupportedConnect,
                scanRoute(input, true, network, supportsConnect = false, isDashConnect = DashConnectUri::isConnectUri)
            )
            // The Send tab, which never runs the legacy parser, calls it an invalid code.
            assertEquals(
                input,
                AdvancedScanAction.Error(wrongNetwork = false),
                AdvancedSendViewModel.scanActionFor(input, network, false, DashConnectUri::isConnectUri, true)
            )
        }
        // Other unrecognised input still takes the legacy path.
        assertEquals(ScanRoute.Legacy, route("garbage", supportsConnect = false))
    }

    /**
     * A recreated MainActivity's view model has not read the setting when the scan result
     * arrives: the route waits for the stored value, so an identity ID scanned in Advanced
     * mode still opens External Send, not Basic mode's contact payment flow.
     */
    @Test
    fun awaitAdvancedMode_waitsForTheStoredSetting_notTheCachedInitialValue() = runBlocking {
        val readLands = CompletableDeferred<Unit>()
        val slowRead = flow {
            readLands.await()
            emit(true)
        }
        val advanced = async { awaitAdvancedMode(slowRead, fallback = { false }) }
        yield()
        assertFalse("still waiting for the read", advanced.isCompleted)
        readLands.complete(Unit)
        assertTrue(advanced.await())
        assertEquals(ScanRoute.ExternalSend(identityId), route(identityId, advanced.await()))
        assertFalse(awaitAdvancedMode(flowOf(false), fallback = { true }))
    }

    @Test
    fun awaitAdvancedMode_aReadThatNeverLands_usesTheFallback() = runBlocking {
        val stuck = flow<Boolean> { awaitCancellation() }
        assertTrue(awaitAdvancedMode(stuck, fallback = { true }, timeoutMs = 50))
        assertFalse(awaitAdvancedMode(stuck, fallback = { false }, timeoutMs = 50))
    }

    @Test
    fun opensInQuickSend_coreAndShieldedOnly() {
        assertTrue(opensInQuickSend(coreAddress, network))
        assertTrue(opensInQuickSend("dash:$coreAddress?amount=1", network))
        // A link naming a DashPay user: External Send pays a contact at their contact address.
        assertTrue(opensInQuickSend("dash:$coreAddress?user=alice", network))
        assertTrue(opensInQuickSend(shieldedAddress, network))
        // Advanced mode's destinations open behind the main screen's lock screen.
        assertFalse(opensInQuickSend(platformAddress, network))
        assertFalse(opensInQuickSend(identityId, network))
        // Not a destination of this network: never routed here (scanRoute gives no ExternalSend).
        assertFalse(opensInQuickSend(mainnetShieldedAddress, network))
    }
}
