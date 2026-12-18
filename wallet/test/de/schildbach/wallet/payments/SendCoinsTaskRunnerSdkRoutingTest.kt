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
package de.schildbach.wallet.payments

import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.security.SecurityFunctions
import de.schildbach.wallet.service.PackageInfoProvider
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.SdkL1SendService
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.wallet.Wallet
import org.bitcoinj.wallet.WalletProtobufSerializer
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.PaymentSubmissionPendingException
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 5b routing tests for [SendCoinsTaskRunner]'s NEUTRAL
 * `sendCoins(String, Dash)` overload — the only send routed through the
 * Kotlin SDK this phase.
 *
 * Invariants under test (the no-double-broadcast contract):
 * - `Broadcast(txid)` → the txid is returned and the dashj send NEVER runs;
 * - `NotBroadcast` → exactly one dashj send runs (unchanged fall-through);
 * - `Ambiguous` → the failure surfaces as a thrown error and the dashj
 *   send NEVER runs (no dashj retry after a maybe-sent SDK tx);
 * - the SDK route's `beforeBroadcast` hook enforces the same
 *   leftover-balance conditions as the dashj path.
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [29], manifest = Config.NONE)
class SendCoinsTaskRunnerSdkRoutingTest {

    private val networkParams: NetworkParameters = TestNet3Params.get()
    private val sdkTxid = "ab".repeat(32)
    private val amount = Dash(1_000_000)

    private lateinit var walletDataProvider: WalletData
    private lateinit var sdkL1SendService: SdkL1SendService
    private lateinit var bridgeFactory: de.schildbach.wallet.service.platform.sdk.SdkBridgedTransactionFactory
    private lateinit var runner: SendCoinsTaskRunner
    private lateinit var wallet: Wallet
    private lateinit var recipientAddress: String

    @Before
    fun setUp() {
        org.bitcoinj.core.Context.propagate(org.bitcoinj.core.Context.getOrCreate(networkParams))
        javaClass.getResourceAsStream("coinjoin.wallet").use {
            wallet = WalletProtobufSerializer().readWallet(it)
        }
        // A valid testnet address that is NOT in the fixture wallet.
        recipientAddress = Address.fromKey(networkParams, ECKey()).toBase58()

        walletDataProvider = mockk(relaxed = true)
        every { walletDataProvider.wallet } returns wallet
        every { walletDataProvider.networkParameters } returns networkParams

        sdkL1SendService = mockk()
        bridgeFactory = mockk(relaxed = true)
        // Phase 5d: pre-cutover in every routing test — the typed overload's
        // route decision, the neutral overload's NotBroadcast fall-through,
        // and the SendRequest-funnel backstop all read it.
        coEvery { sdkL1SendService.cutoverCommitted() } returns false
        // The routing decisions read the strict state; the tests set it through cutoverCommitted.
        coEvery { sdkL1SendService.cutoverCommittedOrThrow() } coAnswers { sdkL1SendService.cutoverCommitted() }

        runner = spyk(
            SendCoinsTaskRunner(
                walletDataProvider,
                mockk<WalletApplication>(relaxed = true),
                mockk<SecurityFunctions>(relaxed = true),
                mockk<PackageInfoProvider>(relaxed = true),
                mockk<AnalyticsService>(relaxed = true),
                mockk<BlockchainIdentityConfig>(relaxed = true),
                mockk<IdentityRepository>(relaxed = true),
                mockk<PlatformRepo>(relaxed = true),
                mockk<TransactionMetadataProvider>(relaxed = true),
                sdkL1SendService,
                mockk(relaxed = true),
                // 5c.0/5c.1 debug probes: relaxed — fire-and-forget observation
                // that must never affect routing.
                mockk(relaxed = true),
                // The bridge factory: here only the send analytics of an SDK send.
                bridgeFactory,
                // Pending-payment barrier: relaxed, so awaitRestored() passes straight through;
                // the installed wallet is still the one each send resolved.
                mockk<PendingDirectPaymentVerifier>(relaxed = true) {
                    every { stillOwnedBy(any()) } returns true
                },
                fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
            )
        )
    }

    /** Stubs the dashj-typed overload so the fall-through is observable without a live send. */
    private fun stubDashjSend(): org.bitcoinj.core.Sha256Hash {
        val txId = org.bitcoinj.core.Sha256Hash.wrap("cd".repeat(32))
        coEvery {
            runner.sendCoins(any<Address>(), any<Coin>(), any(), any(), any(), any())
        } returns txId
        return txId
    }

    @Test
    fun sdkBroadcast_returnsSdkTxid_andNeverRunsTheDashjSend() = runTest {
        stubDashjSend()
        coEvery {
            sdkL1SendService.sendToAddress(recipientAddress, amount, false, any())
        } returns SdkWriteResult.Broadcast(sdkTxid)

        val txid = runner.sendCoins(recipientAddress, amount)

        assertEquals(sdkTxid, txid)
        coVerify(exactly = 0) {
            runner.sendCoins(any<Address>(), any<Coin>(), any(), any(), any(), any())
        }
        // its send analytics, as every other SDK send's
        verify(exactly = 1) { bridgeFactory.logSendInBackground(sdkTxid) }
    }

    @Test
    fun sdkNotBroadcast_withTheCutoverStateUnreadable_neverFallsThroughToDashj() = runTest {
        // After the cutover dashj still shows the SDK's spent inputs as unspent: an unreadable
        // state refuses the payment rather than funding it from dashj.
        stubDashjSend()
        coEvery {
            sdkL1SendService.sendToAddress(recipientAddress, amount, false, any())
        } returns SdkWriteResult.NotBroadcast("refused")
        coEvery { sdkL1SendService.cutoverCommittedOrThrow() } throws IllegalStateException("unreadable")

        val thrown = runCatching { runner.sendCoins(recipientAddress, amount) }.exceptionOrNull()

        assertTrue("refused, not sent: $thrown", thrown is IllegalStateException)
        coVerify(exactly = 0) {
            runner.sendCoins(any<Address>(), any<Coin>(), any(), any(), any(), any())
        }
    }

    @Test
    fun sdkNotBroadcast_fallsThroughToExactlyOneDashjSend() = runTest {
        stubDashjSend()
        coEvery {
            sdkL1SendService.sendToAddress(recipientAddress, amount, false, any())
        } returns SdkWriteResult.NotBroadcast("flag off")

        val txid = runner.sendCoins(recipientAddress, amount)

        assertEquals("cd".repeat(32), txid)
        coVerify(exactly = 1) {
            runner.sendCoins(any<Address>(), any<Coin>(), any(), any(), any(), any())
        }
    }

    @Test
    fun sdkAmbiguous_surfacesAsPending_andNeverRetriesViaDashj() = runTest {
        stubDashjSend()
        val cause = RuntimeException("broadcast outcome unknown")
        coEvery {
            sdkL1SendService.sendToAddress(recipientAddress, amount, false, any())
        } returns SdkWriteResult.Ambiguous(cause)

        try {
            runner.sendCoins(recipientAddress, amount)
            fail("an ambiguous SDK outcome must surface as an error")
        } catch (e: PaymentSubmissionPendingException) {
            // "may have been sent", never a plain failure the caller would retry
            assertSame(cause, e.cause)
        }
        coVerify(exactly = 0) {
            runner.sendCoins(any<Address>(), any<Coin>(), any(), any(), any(), any())
        }
    }

    @Test
    fun dashjParameters_matchTheNeutralArguments_onFallThrough() = runTest {
        val addressSlot = slot<Address>()
        val amountSlot = slot<Coin>()
        coEvery {
            runner.sendCoins(capture(addressSlot), capture(amountSlot), any(), any(), any(), any())
        } returns org.bitcoinj.core.Sha256Hash.wrap("ef".repeat(32))
        coEvery {
            sdkL1SendService.sendToAddress(any(), any(), any(), any())
        } returns SdkWriteResult.NotBroadcast("gate closed")

        runner.sendCoins(recipientAddress, amount, emptyWallet = false)

        assertEquals(recipientAddress, addressSlot.captured.toBase58())
        assertEquals(amount.duffs, amountSlot.captured.value)
    }
}
