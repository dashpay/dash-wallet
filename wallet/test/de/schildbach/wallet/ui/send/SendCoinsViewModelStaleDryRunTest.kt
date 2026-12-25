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
package de.schildbach.wallet.ui.send

import android.app.Application
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import de.schildbach.wallet.Constants
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.BlockchainStateDao
import de.schildbach.wallet.payments.SendCoinsTaskRunner
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddressProvider
import de.schildbach.wallet.service.platform.sdk.SdkL1SendService
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.wallet.SendRequest
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.data.PaymentIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * PR #1608 review (CodeRabbit, SendCoinsViewModel.signAndSendPayment): a send
 * must only use a dry run of THAT send. After a "Max" amount was edited down,
 * the Max dry run stayed published until the edit's debounced dry run
 * started; a confirmation in that window took it, and post-cutover its
 * send-all flag made the smaller amount a send-all — the whole balance. The
 * same holds for a payee change and for a send-all whose balance changed.
 *
 * Deterministic: Robolectric's main-looper clock does not advance on its own,
 * so the amount's 150 ms debounce fires only when a test advances it; dry runs
 * a test must catch mid-way are held in a gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class SendCoinsViewModelStaleDryRunTest {

    private val params = Constants.NETWORK_PARAMETERS
    private val payee1 = Address.fromKey(params, ECKey())
    private val payee2 = Address.fromKey(params, ECKey())
    private val balance = Coin.COIN.multiply(5)

    /** What reached the send runner. */
    private class Sends {
        /** The payment intents of the final (signing) requests, in order. */
        val finalIntents = mutableListOf<PaymentIntent>()

        /** The requests passed to sendCoins, in order, with their recipients. */
        val sent = mutableListOf<SendRequest>()
        val recipients = mutableListOf<Address?>()
    }

    /** Holds the next dry run inside createSendRequest while [armed]. */
    private class DryRunGate {
        val armed = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val open = CountDownLatch(1)

        fun pass() {
            if (armed.getAndSet(false)) {
                entered.countDown()
                check(open.await(10, TimeUnit.SECONDS)) { "dry run never released" }
            }
        }
    }

    private fun runner(
        sends: Sends,
        gate: DryRunGate,
        cutover: Boolean,
        /** The engine mode, when a test changes it; else fixed at [cutover]. */
        engine: MutableStateFlow<Boolean>? = null,
        /** The real engine-mode service, when a test drives its persisted state. */
        modeService: SdkL1SendService? = null,
        /** The fixed-payment reserve; by default one input and two outputs at the send fee rate. */
        feeReserve: Coin = Coin.valueOf(22_600),
        /** The engine's Max; by default unknown, so the least-fee check stands in for it. */
        maxSendable: Coin? = null
    ): SendCoinsTaskRunner {
        val runner = mockk<SendCoinsTaskRunner>(relaxed = true)
        coEvery { runner.sdkSendFeeReserve() } returns feeReserve
        coEvery { runner.sdkMaxSendable() } returns maxSendable
        every { runner.observeMaxSendableReadable() } returns emptyFlow()
        coEvery { runner.sdkSendAllFee(any()) } returns Coin.valueOf(19_200)
        if (modeService != null) {
            coEvery { runner.isCutoverCommitted() } coAnswers { modeService.cutoverCommitted() }
            every { runner.observeCutoverCommitted() } answers { modeService.cutoverCommittedFlow() }
        } else if (engine != null) {
            coEvery { runner.isCutoverCommitted() } coAnswers { engine.value }
            every { runner.observeCutoverCommitted() } returns engine
        } else {
            coEvery { runner.isCutoverCommitted() } returns cutover
            every { runner.observeCutoverCommitted() } returns flowOf(cutover)
        }
        every {
            runner.createSendRequest(any<Boolean>(), any<PaymentIntent>(), any<Boolean>(), any<Boolean>())
        } answers {
            val signInputs = args[2] as Boolean
            if (signInputs) {
                synchronized(sends) { sends.finalIntents += args[1] as PaymentIntent }
            } else {
                gate.pass()
            }
            mockk<SendRequest>(relaxed = true)
        }
        coEvery {
            runner.sendCoins(
                any<SendRequest>(),
                any<Boolean>(),
                any<String>(),
                any<Address>(),
                any<Wallet>(),
                any<Boolean>(),
                any<(String?) -> Unit>(),
                any<() -> Unit>()
            )
        } coAnswers {
            synchronized(sends) {
                sends.sent += args[0] as SendRequest
                sends.recipients += args[3] as Address?
            }
            Sha256Hash.wrap("bb".repeat(32))
        }
        return runner
    }

    private fun buildViewModel(
        runner: SendCoinsTaskRunner,
        maxOutput: MutableStateFlow<Coin>,
        chainState: kotlinx.coroutines.flow.Flow<org.dash.wallet.common.data.entity.BlockchainState?> = emptyFlow(),
        firstSyncDone: Boolean = false
    ): SendCoinsViewModel {
        val wallet = mockk<Wallet>(relaxed = true) {
            every { currentReceiveAddress() } returns Address.fromKey(params, ECKey())
        }
        val walletData = mockk<WalletData>(relaxed = true) {
            every { this@mockk.wallet } returns wallet
            every { observeMaxOutputBalance() } returns maxOutput
        }
        val blockchainStateDao = mockk<BlockchainStateDao> {
            every { observeState() } returns chainState
        }
        // No identity: a plain address payment, no contact lookup.
        val identityRepository = mockk<IdentityRepository>(relaxed = true) {
            coEvery { hasIdentity() } returns false
            coEvery { hasIdentityPreservingErrors() } returns false
        }
        val provider = ContactPaymentAddressProvider(
            cutoverCommitted = { false },
            sdkAccountReader = { _, _ -> null },
            dashjNextAddress = { _, _ -> null },
            dashjMarkUsed = { _, _, _ -> null },
            params = params
        )
        return SendCoinsViewModel(
            walletData,
            mockk<WalletApplication>(relaxed = true),
            blockchainStateDao,
            mockk<org.dash.wallet.common.services.BlockchainStateProvider> {
                every { observeFirstSyncDone() } returns kotlinx.coroutines.flow.flowOf(firstSyncDone)
            },
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            runner,
            mockk(relaxed = true),
            identityRepository,
            mockk(relaxed = true),
            mockk(relaxed = true),
            provider,
            SavedStateHandle()
        )
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Fires the amount's debounced dry run (the main looper's clock is frozen otherwise). */
    private fun fireDebounce() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

    private fun awaitCondition(what: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        idle()
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for: $what" }
            Thread.sleep(20)
            idle()
        }
    }

    /** Waits for [latch], running the main looper meanwhile (dry runs hop through it). */
    private fun awaitLatch(what: String, latch: CountDownLatch) {
        val deadline = System.currentTimeMillis() + 10_000
        idle()
        while (!latch.await(20, TimeUnit.MILLISECONDS)) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for: $what" }
            idle()
        }
    }

    /**
     * The dry run posts dryRunSuccessful only after its outcome is readable, so a test that has
     * just seen the outcome must still wait for the flag.
     */
    private fun awaitDryRunSuccessful(viewModel: SendCoinsViewModel, expected: Boolean) =
        awaitCondition("dryRunSuccessful to be $expected") { viewModel.dryRunSuccessful.value == expected }

    private fun send(viewModel: SendCoinsViewModel, amount: Coin) =
        runBlocking { viewModel.signAndSendPayment(amount, null) }

    /** Opens the send screen paying [payee] with [amount] entered; its dry run is done. */
    private fun open(viewModel: SendCoinsViewModel, payee: Address, amount: Coin) {
        idle() // the balance feed reaches maxOutputAmount
        viewModel.setAmount(amount)
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee.toBase58(), null)) }
        idle()
        assertEquals(amount, viewModel.currentDryRun()?.amount)
        assertEquals(true, viewModel.dryRunSuccessful.value)
    }

    /**
     * After the wallet's first scan a catch-up no longer blocks a fixed amount, but a Max payment
     * is refused by the send until the scan is at the tip, so the screen keeps it blocked too.
     */
    @Test
    fun duringACatchUp_afterTheFirstScan_maxStaysBlocked_aFixedAmountDoesNot() {
        val catchingUp = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 60 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(catchingUp)
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true),
            MutableStateFlow(balance),
            chainState = chain,
            firstSyncDone = true
        )

        open(viewModel, payee1, balance)
        awaitCondition("the chain state is read") { viewModel.isBlockchainReplaying.value == false }
        assertTrue("Max waits for the full scan", viewModel.maxBlockedByCatchUp)

        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }
        awaitCondition("Max is free once synced") { !viewModel.maxBlockedByCatchUp }

        chain.value = catchingUp
        awaitCondition("blocked again when behind") { viewModel.maxBlockedByCatchUp }
        viewModel.setAmount(Coin.COIN)
        fireDebounce()
        awaitCondition("the fixed amount is checked") { viewModel.currentDryRun()?.amount == Coin.COIN }
        assertFalse("a fixed amount may be paid during a catch-up", viewModel.maxBlockedByCatchUp)

        // A send-all that reaches the send anyway (a confirmation shown for a fixed amount,
        // whose dry run a balance change turned into a send-all) sends nothing.
        viewModel.setAmount(balance)
        fireDebounce()
        awaitCondition("the Max is checked again") { viewModel.currentDryRun()?.emptyWallet == true }
        assertThrows(DryRunOutdatedException::class.java) { send(viewModel, balance) }
    }

    /**
     * thepastaclaw on #1721. The dialog shows a fixed 1 DASH payment. A spend seen meanwhile
     * leaves exactly 1 DASH, so the payment is checked again and is now a send-all, with the
     * chain synced. Confirming the dialog must not send that: it is not the payment shown.
     */
    @Test
    fun aFixedPaymentThatBecameASendAll_whileItsConfirmationWasOpen_isNotSent() {
        val sends = Sends()
        val maxOutput = MutableStateFlow(balance)
        val viewModel = buildViewModel(runner(sends, DryRunGate(), cutover = true), maxOutput)
        open(viewModel, payee1, Coin.COIN)
        val shown = viewModel.currentDryRun()!!
        assertFalse("a fixed amount", shown.emptyWallet)

        maxOutput.value = Coin.COIN
        idle()
        viewModel.resetState() // the screen checks the payment again
        awaitCondition("the payment is now a send-all") { viewModel.currentDryRun()?.emptyWallet == true }

        assertThrows(DryRunOutdatedException::class.java) {
            runBlocking { viewModel.signAndSendPayment(Coin.COIN, null, shown) }
        }
        assertTrue("nothing was sent", sends.sent.isEmpty())

        // confirmed again on the dialog of the new dry run, it is sent
        runBlocking { viewModel.signAndSendPayment(Coin.COIN, null, viewModel.currentDryRun()) }
        assertEquals(1, sends.sent.size)
    }

    @Test
    fun aPaymentTheBalanceCovers_isNotRefusedByTheReserveOfSpendingEveryCoin() {
        // One large coin and many small ones: the reserve is at its cap, 0.01 DASH, yet a
        // payment that leaves 50,000 duffs is funded by the large coin for a 22,600-duff fee.
        val cap = Coin.valueOf(1_000_000)
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, feeReserve = cap),
            MutableStateFlow(balance)
        )
        val amount = balance.subtract(Coin.valueOf(50_000))

        open(viewModel, payee1, amount)

        assertFalse(viewModel.isInsufficientFunds)
        assertFalse(viewModel.currentDryRun()?.emptyWallet == true)
        assertEquals(
            "the fee shown is never more than the balance leaves",
            Coin.valueOf(50_000),
            viewModel.currentDryRun()?.feeEstimate
        )
    }

    @Test
    fun aPaymentThatDoesNotLeaveTheLeastFee_isRefused() {
        // 10,000 duffs left: less than any payment costs (one coin in, two outputs: 22,600).
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, feeReserve = Coin.valueOf(1_000_000)),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(10_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()

        assertTrue(viewModel.isInsufficientFunds)
        assertEquals(false, viewModel.dryRunSuccessful.value)
    }

    @Test
    fun aPaymentWithinTheEngineMax_isStillRefused_whenItDoesNotLeaveTheLeastFee() {
        // The engine can say more is payable than the shown balance leaves room for (a lagging
        // balance, or one coin and no change). The confirm dialog adds the fee preview to the
        // amount, so the payment must leave the least fee in the balance the screen shows.
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.subtract(Coin.valueOf(15_000))),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(15_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()

        assertTrue(viewModel.isInsufficientFunds)
        assertEquals(false, viewModel.dryRunSuccessful.value)
    }

    @Test
    fun aP2shPayment_isNotHeldToTheEngineMax() {
        // The engine's Max prices a P2PKH output; a P2SH one is smaller, so it can pay more.
        val p2sh = Address.fromScriptHash(params, ByteArray(20) { 7 })
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.subtract(Coin.valueOf(500_000))),
            MutableStateFlow(balance)
        )
        open(viewModel, p2sh, balance.subtract(Coin.valueOf(100_000)))

        assertFalse(viewModel.isInsufficientFunds)
    }

    @Test
    fun aRefusalByTheEngineMax_doesNotAdjustTheAmount() {
        // The Max can be partial mid-replay: the amount the user entered is kept.
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.subtract(Coin.valueOf(500_000))),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(100_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()

        assertTrue(viewModel.isInsufficientFunds)
        assertFalse(viewModel.shouldAdjustAmount())
    }

    @Test
    fun aPaymentAboveTheEngineMax_isRefused_evenWhenItLeavesTheLeastFee() {
        // Many small coins: the engine's Max is far below balance − least fee.
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.subtract(Coin.valueOf(500_000))),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(100_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()

        assertTrue(viewModel.isInsufficientFunds)
        assertEquals(false, viewModel.dryRunSuccessful.value)
    }

    @Test
    fun aPaymentWithinTheEngineMax_butAboveTheShownBalance_isRefused() {
        // The shown balance lags the engine (startup, a held overlay): the engine already
        // reports more than the screen shows. A payment above the shown balance would get a
        // negative fee preview, so it is refused against the lower of the two.
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.multiply(2)),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.add(Coin.valueOf(100_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()

        assertTrue(viewModel.isInsufficientFunds)
        assertEquals(false, viewModel.dryRunSuccessful.value)
    }

    /**
     * The testnet report: a contact send above the engine's Max left Send disabled with no
     * reason. The screen tells that shortfall apart from a dry run not done yet only for the
     * amount it was found for: an edit makes it the previous amount's.
     */
    @Test
    fun aShortfall_isTheCurrentPaymentsOnly_untilTheAmountChanges() {
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.subtract(Coin.valueOf(500_000))),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(100_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()

        assertTrue(viewModel.isCurrentPaymentUnaffordable)

        viewModel.setAmount(Coin.COIN)
        assertFalse("not checked yet: the shortfall was the previous amount's", viewModel.isCurrentPaymentUnaffordable)
        assertTrue("the previous dry run's failure is still published", viewModel.isInsufficientFunds)

        fireDebounce()
        awaitCondition("the new amount is checked") { viewModel.currentDryRun()?.amount == Coin.COIN }
        assertFalse(viewModel.isCurrentPaymentUnaffordable)
    }

    /**
     * Pre-review on the fix: a shortfall hidden behind the PIN leaves Send enabled, so when an
     * edit makes it the previous amount's the screen must be told (it only was after a success),
     * or Send stays enabled on a payment not checked yet.
     */
    @Test
    fun aShortfallThatStopsBeingCurrent_isPublished_soTheScreenReadsTheGateAgain() {
        val viewModel = buildViewModel(
            runner(Sends(), DryRunGate(), cutover = true, maxSendable = balance.subtract(Coin.valueOf(500_000))),
            MutableStateFlow(balance)
        )
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(100_000)))
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()
        assertTrue(viewModel.isCurrentPaymentUnaffordable)

        var posts = 0
        val observer = androidx.lifecycle.Observer<Boolean> { posts++ }
        viewModel.dryRunSuccessful.observeForever(observer)
        try {
            posts = 0 // observeForever delivers the current value
            viewModel.setAmount(Coin.COIN)
            idle()
            assertTrue("the screen is told the shortfall is no longer the payment's", posts > 0)
            assertEquals(false, viewModel.dryRunSuccessful.value)
            assertNull(viewModel.currentDryRun())
        } finally {
            viewModel.dryRunSuccessful.removeObserver(observer)
        }
    }

    @Test
    fun aPaymentRefusedOnAPartialEngineMax_isCheckedAgain_whenTheSyncStateMoves() {
        // Mid-replay the engine's Max is partial while the shown balance is held. When the
        // replay ends the balance does not move, so only the sync state can check it again.
        var max: Coin = Coin.valueOf(100_000)
        val runner = runner(Sends(), DryRunGate(), cutover = true)
        coEvery { runner.sdkMaxSendable() } coAnswers { max }
        val replaying = org.dash.wallet.common.data.entity.BlockchainState(true).apply { percentageSync = 100 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(replaying)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        val amount = balance.subtract(Coin.valueOf(100_000))
        idle()
        viewModel.setAmount(amount)
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()
        awaitCondition("refused on the partial Max") { viewModel.isInsufficientFunds }

        max = balance.subtract(Coin.valueOf(20_000))
        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }

        awaitCondition("checked again once the replay ends") { viewModel.dryRunSuccessful.value == true }
        assertFalse(viewModel.isInsufficientFunds)
    }

    @Test
    fun aPaymentPassedWithoutTheEngineMax_isCheckedAgain_whenTheSyncStateMoves() {
        // During catch-up the Max is unknown and the least-fee check passes the payment. Once
        // the scan reaches the tip the Max is known and lower (many small coins); the balance
        // does not move, so only the sync state can check the payment again.
        var max: Coin? = null
        val runner = runner(Sends(), DryRunGate(), cutover = true)
        coEvery { runner.sdkMaxSendable() } coAnswers { max }
        val catchingUp = org.dash.wallet.common.data.entity.BlockchainState(true).apply { percentageSync = 100 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(catchingUp)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        open(viewModel, payee1, balance.subtract(Coin.valueOf(100_000)))

        max = balance.subtract(Coin.valueOf(500_000))
        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }

        awaitCondition("refused once the Max is known") { viewModel.isInsufficientFunds }
        awaitDryRunSuccessful(viewModel, false)
    }

    @Test
    fun aPaymentPassedWithoutTheEngineMax_isCheckedAgain_whenTheScanReachesTheTip() {
        // Post-cutover the replay flag stays false and the header height is already at the tip:
        // only the scan's progress moves when it catches up and the Max becomes readable.
        var max: Coin? = null
        val runner = runner(Sends(), DryRunGate(), cutover = true)
        coEvery { runner.sdkMaxSendable() } coAnswers { max }
        val scanning = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 60 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(scanning)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        open(viewModel, payee1, balance.subtract(Coin.valueOf(100_000)))

        max = balance.subtract(Coin.valueOf(500_000))
        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }

        awaitCondition("refused once the scan is at the tip") { viewModel.isInsufficientFunds }
        awaitDryRunSuccessful(viewModel, false)
    }

    @Test
    fun aPaymentPassedWithoutTheEngineMax_isCheckedAgain_whenTheEnginesMaxBecomesReadable() {
        // A reconnect at the same tip: the Room state (replay flag, height, progress) does not
        // move, only the engine's own full-scan gate opens and its Max becomes readable.
        var max: Coin? = null
        val readable = MutableStateFlow(false)
        val runner = runner(Sends(), DryRunGate(), cutover = true)
        coEvery { runner.sdkMaxSendable() } coAnswers { max }
        every { runner.observeMaxSendableReadable() } returns readable
        val synced = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(synced)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        open(viewModel, payee1, balance.subtract(Coin.valueOf(100_000)))

        max = balance.subtract(Coin.valueOf(500_000))
        readable.value = true

        awaitCondition("refused once the engine's Max is readable") { viewModel.isInsufficientFunds }
        awaitDryRunSuccessful(viewModel, false)
    }

    @Test
    fun aSyncMove_duringSubmission_doesNotClearTheConfirmedDryRun() {
        // A pass made without the Max during catch-up is confirmed and submitted. The scan
        // reaching the tip while the send waits must not re-run the dry run from under it.
        val sends = Sends()
        val runner = runner(sends, DryRunGate(), cutover = true)
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        coEvery { runner.awaitPaymentReadiness() } coAnswers {
            waiting.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "readiness never released" }
        }
        val catchingUp = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 60 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(catchingUp)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        open(viewModel, payee1, Coin.COIN)
        val confirmed = viewModel.currentDryRun()

        var failure: Throwable? = null
        val sending = thread {
            try {
                runBlocking { viewModel.signAndSendPayment(Coin.COIN, null, confirmed) }
            } catch (t: Throwable) {
                failure = t
            }
        }
        assertTrue(waiting.await(10, TimeUnit.SECONDS))
        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }
        idle()
        Thread.sleep(300) // a re-run, if one were scheduled, runs on IO
        idle()
        release.countDown()
        sending.join(10_000)

        assertEquals(null, failure)
        assertEquals(1, sends.sent.size)
    }

    @Test
    fun aRecheckQueuedBeforeSubmission_doesNotClearTheConfirmedDryRun() {
        // The sync move queues a re-check while the payment is still being entered; the user
        // confirms before it runs. When it runs, the send has claimed the outcome it confirmed.
        val sends = Sends()
        val runner = runner(sends, DryRunGate(), cutover = true)
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        coEvery { runner.awaitPaymentReadiness() } coAnswers {
            waiting.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "readiness never released" }
        }
        val catchingUp = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 60 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(catchingUp)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        open(viewModel, payee1, Coin.COIN)
        val confirmed = viewModel.currentDryRun()

        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }
        // The sync observer runs and queues its re-check on the main thread, which has not run yet.
        shadowOf(Looper.getMainLooper()).runOneTask()

        var failure: Throwable? = null
        val sending = thread {
            try {
                runBlocking { viewModel.signAndSendPayment(Coin.COIN, null, confirmed) }
            } catch (t: Throwable) {
                failure = t
            }
        }
        assertTrue(waiting.await(10, TimeUnit.SECONDS))
        idle() // the queued re-check runs now
        Thread.sleep(300) // its dry run, on IO
        idle()
        release.countDown()
        sending.join(10_000)

        assertEquals(null, failure)
        assertEquals(1, sends.sent.size)
    }

    @Test
    fun aPaymentRefusedOnAPartialEngineMax_isCheckedAgain_whenTheSyncStateMovesDuringTheRead() {
        // The replay ends while the Max is being read: no outcome is published yet, so the
        // sync observer has nothing to check again. The refusal must catch it when it publishes.
        val readEntered = CountDownLatch(1)
        val readRelease = CountDownLatch(1)
        var max: Coin = Coin.valueOf(100_000)
        val runner = runner(Sends(), DryRunGate(), cutover = true)
        coEvery { runner.sdkMaxSendable() } coAnswers {
            val read = max
            if (readEntered.count > 0) {
                readEntered.countDown()
                check(readRelease.await(10, TimeUnit.SECONDS)) { "Max read never released" }
            }
            read
        }
        val replaying = org.dash.wallet.common.data.entity.BlockchainState(true).apply { percentageSync = 100 }
        val chain = MutableStateFlow<org.dash.wallet.common.data.entity.BlockchainState?>(replaying)
        val viewModel = buildViewModel(runner, MutableStateFlow(balance), chainState = chain, firstSyncDone = true)
        idle()
        viewModel.setAmount(balance.subtract(Coin.valueOf(100_000)))
        // Its dry run runs inside the resolution, so off this thread: this one moves the sync state.
        val init = thread {
            runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        }
        awaitLatch("the Max read started", readEntered)

        // The read still out returns the partial Max it was entered with; any later read the full one.
        max = balance.subtract(Coin.valueOf(20_000))
        chain.value = org.dash.wallet.common.data.entity.BlockchainState(false).apply { percentageSync = 100 }
        idle() // the sync observer sees the move while the read is still out
        readRelease.countDown()
        init.join(10_000)

        awaitCondition("checked again after the stale refusal") { viewModel.dryRunSuccessful.value == true }
        assertFalse(viewModel.isInsufficientFunds)
    }

    @Test
    fun maxAmount_isSentAsSendAll() {
        // The baseline the fix must keep: an unedited Max is a send-all.
        val sends = Sends()
        val viewModel = buildViewModel(runner(sends, DryRunGate(), cutover = true), MutableStateFlow(balance))
        open(viewModel, payee1, balance)
        assertTrue(viewModel.currentDryRun()?.emptyWallet == true)

        send(viewModel, balance)

        assertEquals(1, sends.sent.size)
        assertTrue("an unedited Max is a send-all", sends.sent[0].emptyWallet)
    }

    @Test
    fun maxEditedDown_confirmBeforeTheNewDryRun_isRefused_thenSendsExactlyTheSmallerAmount() {
        val sends = Sends()
        val viewModel = buildViewModel(runner(sends, DryRunGate(), cutover = true), MutableStateFlow(balance))
        open(viewModel, payee1, balance)
        assertTrue("the Max dry run is a send-all", viewModel.currentDryRun()?.emptyWallet == true)

        // The user edits Max down to 1 DASH; its dry run is debounced and has
        // not started — the Max dry run is still the published one.
        viewModel.setAmount(Coin.COIN)
        idle()

        // The screen cannot continue...
        assertNull("no dry run of 1 DASH yet", viewModel.currentDryRun())
        assertNull(viewModel.dryrunSendRequest)
        assertEquals(false, viewModel.dryRunSuccessful.value)
        // ...and a confirmation that gets through anyway sends nothing: the
        // Max dry run is not carried onto 1 DASH as a send-all.
        assertThrows(DryRunOutdatedException::class.java) { send(viewModel, Coin.COIN) }
        assertTrue("nothing was sent", sends.sent.isEmpty())
        assertTrue("no send request was even built", sends.finalIntents.isEmpty())

        // The screen dismisses the error (resetState), which checks the
        // payment again: the 1 DASH dry run. (The edit's debounced dry run is
        // left unfired so this is the only one running.)
        viewModel.resetState()
        awaitCondition("the 1 DASH dry run") { viewModel.currentDryRun()?.amount == Coin.COIN }
        assertFalse(viewModel.currentDryRun()?.emptyWallet ?: true)
        awaitDryRunSuccessful(viewModel, true)

        send(viewModel, Coin.COIN)

        assertEquals(1, sends.sent.size)
        assertFalse("1 DASH is not a send-all", sends.sent[0].emptyWallet)
        assertEquals("exactly 1 DASH", Coin.COIN.value, sends.finalIntents.single().amount?.value)
        assertEquals(listOf<Address?>(payee1), sends.recipients)
    }

    @Test
    fun maxEditedDown_theNewDryRunIsNotASendAll_evenWhenItsSendIsTheOnlyOne() {
        // Same edit, confirmed only once the edit's dry run is done: a plain
        // send of exactly the smaller amount (no refusal on the way).
        val sends = Sends()
        val viewModel = buildViewModel(runner(sends, DryRunGate(), cutover = true), MutableStateFlow(balance))
        open(viewModel, payee1, balance)

        viewModel.setAmount(Coin.COIN)
        fireDebounce()
        awaitCondition("the 1 DASH dry run") { viewModel.currentDryRun()?.amount == Coin.COIN }

        send(viewModel, Coin.COIN)

        assertFalse(sends.sent.single().emptyWallet)
        assertEquals(Coin.COIN.value, sends.finalIntents.single().amount?.value)
    }

    @Test
    fun sendAll_balanceChanged_isCheckedAgain_andSentAsAPlainSend() {
        // A Max decided against a 5 DASH balance; 1 DASH arrives before the
        // confirmation. 5 DASH is no longer everything: it must not drain 6.
        val sends = Sends()
        val gate = DryRunGate()
        val maxOutput = MutableStateFlow(balance)
        val viewModel = buildViewModel(runner(sends, gate, cutover = true), maxOutput)
        open(viewModel, payee1, balance)

        gate.armed.set(true)
        maxOutput.value = balance.add(Coin.COIN)
        awaitLatch("the payment checked again", gate.entered)

        assertNull(viewModel.currentDryRun())
        assertEquals(false, viewModel.dryRunSuccessful.value)
        assertThrows(DryRunNotReadyException::class.java) { send(viewModel, balance) }
        assertTrue(sends.sent.isEmpty())

        // Dismissing the error checks the payment again (the held dry run is
        // released only after that one is done: it is superseded, and dropped).
        viewModel.resetState()
        awaitCondition("the new balance's dry run") { viewModel.currentDryRun() != null }
        gate.open.countDown()
        assertFalse(viewModel.currentDryRun()?.emptyWallet ?: true)

        send(viewModel, balance)

        assertFalse("5 of 6 DASH is not a send-all", sends.sent.single().emptyWallet)
        assertEquals(balance.value, sends.finalIntents.single().amount?.value)
    }

    /**
     * Opens the send screen paying [payee1] with [amount] entered, holding its
     * dry run after it read the balance; returns the resolution's thread.
     */
    private fun openWithHeldDryRun(viewModel: SendCoinsViewModel, gate: DryRunGate, amount: Coin): Thread {
        idle() // the balance feed reaches maxOutputAmount
        viewModel.setAmount(amount)
        gate.armed.set(true)
        val init = thread {
            runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        }
        awaitLatch("the dry run read the balance", gate.entered)
        return init
    }

    @Test
    fun maxDryRunRunning_balanceRises_itsStaleSendAllIsReplaced_andSentAsAPlainSend() {
        // PR #1608 review: the Max dry run read 5 DASH; 1 DASH arrived while it
        // was still running, so the balance observer saw no outcome to check
        // again. The dry run then published a send-all of 5 that the screen
        // must not use (the balance is 6) — and nothing checked the payment
        // again: Continue stayed blocked until the user edited the amount.
        val sends = Sends()
        val gate = DryRunGate()
        val maxOutput = MutableStateFlow(balance)
        val viewModel = buildViewModel(runner(sends, gate, cutover = true), maxOutput)
        val init = openWithHeldDryRun(viewModel, gate, balance)

        maxOutput.value = balance.add(Coin.COIN)
        idle() // the balance observer runs while the Max dry run is held
        assertNull(viewModel.currentDryRun())

        gate.open.countDown()
        init.join(10_000)
        assertFalse("the resolution finished", init.isAlive)

        // Its send-all of 5 is stale; a replacement checks 5 of 6 DASH.
        awaitCondition("the replacement dry run") { viewModel.currentDryRun() != null }
        assertFalse("5 of 6 DASH is not a send-all", viewModel.currentDryRun()?.emptyWallet ?: true)
        awaitDryRunSuccessful(viewModel, true)

        send(viewModel, balance)

        assertFalse(sends.sent.single().emptyWallet)
        assertEquals(balance.value, sends.finalIntents.single().amount?.value)
        assertEquals(listOf<Address?>(payee1), sends.recipients)
    }

    @Test
    fun dryRunRunning_balanceRisesToTheAmount_itsStaleFailureIsReplaced_bySendAll() {
        // The reverse: 6 DASH entered against a 5 DASH balance (unaffordable);
        // 1 DASH arrives while that dry run runs. 6 DASH is now everything:
        // the replacement makes it a send-all, without the user editing.
        val sends = Sends()
        val gate = DryRunGate()
        val maxOutput = MutableStateFlow(balance)
        val viewModel = buildViewModel(runner(sends, gate, cutover = true), maxOutput)
        val newBalance = balance.add(Coin.COIN)
        val init = openWithHeldDryRun(viewModel, gate, newBalance)

        maxOutput.value = newBalance
        idle()

        gate.open.countDown()
        init.join(10_000)
        assertFalse("the resolution finished", init.isAlive)

        awaitCondition("the replacement dry run") { viewModel.currentDryRun() != null }
        assertTrue("6 of 6 DASH is a send-all", viewModel.currentDryRun()?.emptyWallet == true)
        assertFalse(viewModel.isInsufficientFunds)
        awaitDryRunSuccessful(viewModel, true)

        send(viewModel, newBalance)

        assertTrue(sends.sent.single().emptyWallet)
        assertEquals(listOf<Address?>(payee1), sends.recipients)
    }

    @Test
    fun payeeChanged_thePreviousPayeesDryRunIsNotUsed() {
        // The screen re-resolves its payee (a contact's re-resolution after a
        // send, or a re-initialization) while the previous payee's dry run is
        // published: until the new payee's dry run is done, nothing is sent.
        val sends = Sends()
        val gate = DryRunGate()
        val viewModel = buildViewModel(runner(sends, gate, cutover = false), MutableStateFlow(balance))
        open(viewModel, payee1, Coin.COIN)
        val previousDryRun = viewModel.currentDryRun()

        gate.armed.set(true)
        val reinit = thread {
            runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee2.toBase58(), null)) }
        }
        awaitLatch("the new payee's dry run started", gate.entered)

        // The new payee is published; its dry run is held.
        assertEquals(payee2.toBase58(), viewModel.basePaymentIntent.getAddress(Constants.ADDRESS_NETWORK))
        assertTrue(viewModel.everythingPlausible())
        assertNull("payee 1's dry run is not payee 2's", viewModel.currentDryRun())
        assertEquals(false, viewModel.dryRunSuccessful.value)
        assertThrows(DryRunNotReadyException::class.java) { send(viewModel, Coin.COIN) }
        assertTrue(sends.sent.isEmpty())

        gate.open.countDown()
        awaitCondition("payee 2's dry run") { !reinit.isAlive && viewModel.currentDryRun() != null }
        assertNotEquals(previousDryRun?.request, viewModel.currentDryRun()?.request)

        // thepastaclaw on #1721: a confirmation shown for payee 1 does not cover payee 2's
        // payment, though the amount, the send-all decision and the fee are the same.
        assertThrows(DryRunOutdatedException::class.java) {
            runBlocking { viewModel.signAndSendPayment(Coin.COIN, null, previousDryRun) }
        }
        assertTrue(sends.sent.isEmpty())

        send(viewModel, Coin.COIN)
        assertEquals(listOf<Address?>(payee2), sends.recipients)
    }

    // ── the engine mode (PR #1608 review, round 9) ──────────────────────

    @Test
    fun engineModeChanges_afterASuccessfulDryRun_thePaymentIsCheckedAgain_beforeAnySend() {
        // The cutover commits while the screen holds a pre-cutover dry run: a
        // send with it is refused, so it must not stay confirmable — the
        // payment is checked again on the new engine without the user editing.
        val sends = Sends()
        val gate = DryRunGate()
        val engine = MutableStateFlow(false)
        val viewModel = buildViewModel(runner(sends, gate, cutover = false, engine), MutableStateFlow(balance))
        open(viewModel, payee1, Coin.COIN)
        assertNull("a pre-cutover dry run", viewModel.currentDryRun()?.feeEstimate)

        gate.armed.set(true)
        engine.value = true
        awaitLatch("the payment checked again on the new engine", gate.entered)

        assertNull(viewModel.currentDryRun())
        assertEquals(false, viewModel.dryRunSuccessful.value)
        assertThrows(DryRunNotReadyException::class.java) { send(viewModel, Coin.COIN) }
        assertTrue(sends.sent.isEmpty())

        gate.open.countDown()
        awaitCondition("the post-cutover dry run") { viewModel.currentDryRun() != null }
        assertTrue("a post-cutover dry run", viewModel.currentDryRun()?.feeEstimate != null)
        awaitDryRunSuccessful(viewModel, true)

        send(viewModel, Coin.COIN)
        assertEquals(listOf<Address?>(payee1), sends.recipients)
    }

    @Test
    fun engineModeChanges_whileTheDryRunRuns_itsStaleOutcomeIsReplaced() {
        // The dry run read the pre-cutover mode; the cutover commits before it
        // publishes, so the mode observer saw no outcome to check again.
        val sends = Sends()
        val gate = DryRunGate()
        val engine = MutableStateFlow(false)
        val viewModel = buildViewModel(runner(sends, gate, cutover = false, engine), MutableStateFlow(balance))
        val init = openWithHeldDryRun(viewModel, gate, Coin.COIN)

        engine.value = true
        idle() // the mode observer runs while the dry run is held
        assertNull(viewModel.currentDryRun())

        gate.open.countDown()
        init.join(10_000)
        assertFalse("the resolution finished", init.isAlive)

        awaitCondition("the post-cutover replacement") { viewModel.currentDryRun() != null }
        assertTrue(viewModel.currentDryRun()?.feeEstimate != null)
        awaitDryRunSuccessful(viewModel, true)
        send(viewModel, Coin.COIN)
        assertEquals(listOf<Address?>(payee1), sends.recipients)
    }

    @Test
    fun engineModeObservationFailsOnce_theScreenRefusesWhileUnknown_thenRecovers_withoutBeingRecreated() {
        // PR #1608 review: the first observation of the cutover state fails on
        // a CUT_OVER install. It used to read as "not committed" and end the
        // flow, so every (committed) dry run looked stale for the screen's
        // lifetime and Continue stayed blocked. Now the mode is unknown — no
        // dry run is vouched for, nothing is sent — until the re-observation
        // reads the persisted state, and the same screen can send again.
        val subscriptions = AtomicInteger()
        // The store as BaseConfig serves it: `observe` rescues a failed read
        // as an absent key and ends; `observePreservingErrors` keeps it.
        fun observed(): kotlinx.coroutines.flow.Flow<String?> =
            if (subscriptions.getAndIncrement() == 0) {
                flow { throw IOException("preferences unreadable") }
            } else {
                flowOf("CUT_OVER")
            }
        val config = mockk<DashPayConfig> {
            coEvery { get(DashPayConfig.CUTOVER_STATE) } returns "CUT_OVER"
            every { observePreservingErrors(DashPayConfig.CUTOVER_STATE) } answers { observed() }
            every { observe(DashPayConfig.CUTOVER_STATE) } answers {
                observed().catch { e -> if (e is IOException) emit(null) else throw e }
            }
        }
        val modeService = SdkL1SendService(
            source = mockk(relaxed = true),
            dashPayConfig = config,
            isValidAddress = { true },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        )
        val sends = Sends()
        val viewModel = buildViewModel(
            runner(sends, DryRunGate(), cutover = true, modeService = modeService),
            MutableStateFlow(balance)
        )

        idle() // the balance feed, and the failed first observation
        viewModel.setAmount(Coin.COIN)
        runBlocking { viewModel.initPaymentIntent(PaymentIntent.fromAddress(payee1.toBase58(), null)) }
        idle()
        assertNull("no dry run is vouched for while the mode is unknown", viewModel.currentDryRun())
        assertEquals(false, viewModel.dryRunSuccessful.value)
        assertThrows(DryRunOutdatedException::class.java) { send(viewModel, Coin.COIN) }
        assertTrue(sends.sent.isEmpty())
        viewModel.resetState() // as the screen does after a failed send
        idle()

        // The re-observation's backoff (the main looper's clock, not the wall's).
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        awaitCondition("the committed dry run vouched for again") { viewModel.currentDryRun() != null }
        assertTrue("a post-cutover dry run", viewModel.currentDryRun()?.feeEstimate != null)
        awaitDryRunSuccessful(viewModel, true)

        send(viewModel, Coin.COIN)
        assertEquals(listOf<Address?>(payee1), sends.recipients)
    }
}
