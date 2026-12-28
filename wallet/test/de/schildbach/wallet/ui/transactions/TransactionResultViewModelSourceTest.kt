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

package de.schildbach.wallet.ui.transactions

import androidx.lifecycle.viewModelScope
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.database.dao.TopUpsDao
import de.schildbach.wallet.database.entity.TopUp
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.service.platform.sdk.AssetLockKind
import de.schildbach.wallet.service.platform.sdk.AssetLockKindResolver
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.service.platform.sdk.SdkTopUpRecoveryService
import de.schildbach.wallet.service.platform.sdk.L1TxUiDirection
import de.schildbach.wallet.service.platform.sdk.L1TxUiStatus
import de.schildbach.wallet.service.platform.sdk.SdkTxDetail
import de.schildbach.wallet.service.platform.sdk.SdkTxDetailProvider
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import de.schildbach.wallet.util.toTxId
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.ServiceName
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.Observer
import org.junit.Rule
import de.schildbach.wallet.ui.TransactionResultViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.wallet.Wallet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Where the result and history sheets read a transaction from ([TransactionResultViewModel.init]).
 *
 * After the cutover the SDK owns L1 and the dashj wallet is frozen; reading it (its read lock)
 * is what held a send's success screen blank while the dashj commit of the send ran. So after
 * the cutover a send's result screen reads only the SDK store and fills in when its row lands;
 * the history sheet falls back to dashj only for a transaction the SDK store does not hold.
 * Before the cutover nothing changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransactionResultViewModelSourceTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val txId = Sha256Hash.wrap("ab".repeat(32))
    private val walletData = mockk<WalletData>(relaxed = true)
    private val sdkTxDetailProvider = mockk<SdkTxDetailProvider>()
    private val cutoverUiDataService = mockk<CutoverUiDataService>(relaxed = true)
    private val txDisplayCacheDao = mockk<TxDisplayCacheDao>(relaxed = true)
    private val dashPayProfileDao = mockk<DashPayProfileDao>(relaxed = true)
    private val transactionMetadataProvider = mockk<TransactionMetadataProvider>(relaxed = true)
    private val refreshBus = DisplayCacheRefreshBus()
    private val assetLockKindResolver = mockk<AssetLockKindResolver>(relaxed = true)
    private val sdkTopUpRecoveryService = mockk<SdkTopUpRecoveryService>(relaxed = true)
    private val giftCardDao = mockk<GiftCardDao>(relaxed = true)
    private val topUpsDao = mockk<TopUpsDao>(relaxed = true)
    private val row = MutableStateFlow<TxDisplayCacheEntry?>(null)
    private var viewModel: TransactionResultViewModel? = null

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { txDisplayCacheDao.observeEntryById(txId.toString()) } returns row
        // the sheet reads the row again on each change Room reports
        coEvery { txDisplayCacheDao.getEntriesByIds(listOf(txId.toString())) } answers { listOfNotNull(row.value) }
    }

    @After
    fun tearDown() {
        // Joined, not only cancelled: a test can end on a value set inside a withContext(IO), which
        // then resumes on Main; after resetMain() that fails, in whichever test runs next.
        try {
            runBlocking { withTimeout(5_000) { viewModel?.viewModelScope?.coroutineContext?.job?.cancelAndJoin() } }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun detail(status: L1TxUiStatus = L1TxUiStatus.PENDING) = SdkTxDetail(
        txIdDisplayHex = txId.toString(),
        netAmountDuffs = -100_226L,
        feeDuffs = 226L,
        timestampMs = 1_700_000_000_000L,
        status = status,
        direction = L1TxUiDirection.OUTGOING,
        inputAddresses = emptyList(),
        outputAddresses = listOf("yMY5bqWcknGy5xYBHSsh2xvHZiJsRucjuy"),
        hasOpReturn = false
    )

    private fun displayRow(statusText: String, contactUserId: String? = null) = TxDisplayCacheEntry(
        rowId = txId.toString(),
        title = "Sent",
        valueSatoshis = -100_226L,
        iconType = 0,
        iconBgType = 0,
        statusText = statusText,
        comment = "",
        transactionAmount = 1,
        time = 1_700_000_000_000L,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = "USD",
        exchangeRateFiatValue = 300_000L,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = contactUserId
    )

    private fun newViewModel(cutOver: Boolean?): TransactionResultViewModel {
        every { cutoverUiDataService.cutoverOwnershipCommittedBlocking(any()) } returns (cutOver ?: true)
        every { cutoverUiDataService.cutoverOwnershipCommittedBlocking() } returns (cutOver ?: true)
        every { cutoverUiDataService.cutoverOwnershipCommittedOrNullBlocking(any()) } returns cutOver
        every { cutoverUiDataService.cutoverOwnershipCommittedOrNullBlocking() } returns cutOver
        return TransactionResultViewModel(
            transactionMetadataProvider = transactionMetadataProvider,
            giftCardDao = giftCardDao,
            walletData = walletData,
            swapOrderDao = mockk(relaxed = true),
            configuration = mockk(relaxed = true),
            dashPayProfileDao = dashPayProfileDao,
            topUpsDao = topUpsDao,
            identityRepository = mockk(relaxed = true),
            platformRepo = mockk(relaxed = true),
            sdkTxDetailProvider = sdkTxDetailProvider,
            cutoverUiDataService = cutoverUiDataService,
            assetLockKindResolver = assetLockKindResolver,
            sdkTopUpRecoveryService = sdkTopUpRecoveryService,
            shieldedBalanceService = mockk(relaxed = true),
            txDisplayCacheDao = txDisplayCacheDao,
            displayCacheRefreshBus = refreshBus,
            unconfirmedTxRemovalService = mockk(relaxed = true),
            analytics = mockk(relaxed = true),
            walletApplication = mockk(relaxed = true)
        ).also { viewModel = it }
    }

    /** The names arrive once the metadata is read on another thread. */
    private fun awaitNames(names: List<String>, vararg expected: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (names.size < expected.size && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(expected.toList(), names.toList())
    }

    private fun <T> Flow<T?>.awaitValue(): T = runBlocking { withTimeout(5_000) { filterNotNull().first() } }

    @Test
    fun `after the cutover a send's result screen reads the SDK and never the dashj wallet`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail()

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)

        assertEquals(detail(), vm.sdkTxDetail.awaitValue())
        assertNull(vm.transaction.value)
        verify(exactly = 0) { walletData.wallet }
    }

    @Test
    fun `a gift card payment has an empty merchant until its card is restored`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail()
        every { transactionMetadataProvider.observeTransactionMetadata(any<org.dash.wallet.common.data.TxId>()) } returns
            flowOf(mockk(relaxed = true) { every { service } returns ServiceName.CardsRelay })
        val cards = MutableStateFlow(emptyList<GiftCard>())
        every { giftCardDao.observeCardForTransaction(any()) } returns cards

        val vm = newViewModel(cutOver = true)
        vm.init(txId)
        val names = java.util.concurrent.CopyOnWriteArrayList<String>()
        val observer = Observer<String> { names.add(it) }
        vm.merchantName.observeForever(observer)
        try {
            awaitNames(names, "")

            // restored while the sheet is open
            cards.value = listOf(GiftCard.fromHex(txId.toString(), merchantName = "Acme"))
            awaitNames(names, "", "Acme")
        } finally {
            vm.merchantName.removeObserver(observer)
        }
    }

    @Test
    fun `after the cutover the result screen fills in when the SDK row lands`() {
        var stored: SdkTxDetail? = null
        coEvery { sdkTxDetailProvider.load(txId.toString()) } answers { stored }

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        runBlocking { coVerify(timeout = 5_000) { sdkTxDetailProvider.load(txId.toString()) } }
        assertNull(vm.sdkTxDetail.value)

        // The SDK pipeline inserts the display row as it records the send.
        stored = detail()
        row.value = displayRow(statusText = "Sending")

        assertEquals(detail(), vm.sdkTxDetail.awaitValue())
        verify(exactly = 0) { walletData.wallet }
    }

    @Test
    fun `after the cutover the IS lock updates the sheet in place`() {
        var stored = detail(L1TxUiStatus.PENDING)
        coEvery { sdkTxDetailProvider.load(txId.toString()) } answers { stored }

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        assertEquals(L1TxUiStatus.PENDING, vm.sdkTxDetail.awaitValue().status)

        stored = detail(L1TxUiStatus.INSTANT_LOCKED)
        row.value = displayRow(statusText = "Sent")

        runBlocking {
            withTimeout(5_000) { vm.sdkTxDetail.first { it?.status == L1TxUiStatus.INSTANT_LOCKED } }
        }
        // A changed detail checks the stored metadata row against the SDK store again: once for
        // the first detail, once for the update.
        coVerify(timeout = 5_000, exactly = 2) { transactionMetadataProvider.importTransactionMetadata(txId.toTxId()) }
    }

    @Test
    fun `after the cutover the sheet shows the fiat rate and contact of the display row`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail()
        val contact = DashPayProfile(userId = "contact-id", username = "alice", displayName = "Alice")
        every { dashPayProfileDao.observeByUserId("contact-id") } returns flowOf(contact)
        row.value = displayRow(statusText = "Sent", contactUserId = "contact-id")

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)

        val sheet = runBlocking {
            withTimeout(5_000) { vm.sdkTxSheet.first { it?.contact != null && it.exchangeRate != null } }
        }
        assertEquals(contact, sheet?.contact)
        assertEquals("USD", sheet?.exchangeRate?.fiat?.currencyCode)
        assertEquals(300_000L, sheet?.exchangeRate?.fiat?.value)
    }

    @Test
    fun `after the cutover the history sheet shows dashj only for a transaction the SDK does not hold`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns null
        coEvery { sdkTxDetailProvider.presenceOf(txId.toTxId()) } returns SdkTxPresence.ABSENT
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet

        val vm = newViewModel(cutOver = true)
        vm.init(txId)

        assertEquals(tx, vm.transaction.awaitValue())
        assertNull(vm.sdkTxDetail.value)
    }

    @Test
    fun `after the cutover a failed SDK read never selects the frozen dashj copy`() {
        // The store could not be read: nothing says the SDK does not hold it, and the dashj copy
        // of an SDK-authored send is wrong (dashj does not know its inputs). Wait for the SDK.
        var stored: SdkTxDetail? = null
        coEvery { sdkTxDetailProvider.load(txId.toString()) } answers { stored }
        coEvery { sdkTxDetailProvider.presenceOf(txId.toTxId()) } returns SdkTxPresence.UNAVAILABLE
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet

        val vm = newViewModel(cutOver = true)
        vm.init(txId)
        runBlocking { coVerify(timeout = 5_000) { sdkTxDetailProvider.presenceOf(txId.toTxId()) } }

        stored = detail()
        row.value = displayRow(statusText = "Sent")

        assertEquals(detail(), vm.sdkTxDetail.awaitValue())
        assertNull(vm.transaction.value)
        verify(exactly = 0) { walletData.wallet }
    }

    @Test
    fun `after the cutover a dashj-only transaction is shown once an unreadable store answers not held`() {
        // The store could not be read at first: the sheet waits, and asks again until it answers.
        // A transaction the SDK does not hold must not stay blank once it does.
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns null
        var answers = 0
        coEvery { sdkTxDetailProvider.presenceOf(txId.toTxId()) } answers {
            if (++answers == 1) SdkTxPresence.UNAVAILABLE else SdkTxPresence.ABSENT
        }
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet

        val vm = newViewModel(cutOver = true)
        vm.init(txId)

        assertEquals(tx, vm.transaction.awaitValue())
        assertNull(vm.sdkTxDetail.value)
    }

    @Test
    fun `after the cutover a transaction the SDK records while dashj is read shows the SDK's copy`() {
        // Reading dashj can wait behind its wallet lock; the SDK may record the transaction then.
        var stored: SdkTxDetail? = null
        coEvery { sdkTxDetailProvider.load(txId.toString()) } answers { stored }
        var answers = 0
        coEvery { sdkTxDetailProvider.presenceOf(txId.toTxId()) } answers {
            if (++answers == 1) SdkTxPresence.ABSENT else SdkTxPresence.HELD
        }
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } answers {
            stored = detail() // recorded while dashj was read
            tx
        }
        every { walletData.wallet } returns wallet

        val vm = newViewModel(cutOver = true)
        vm.init(txId)

        assertEquals(detail(), vm.sdkTxDetail.awaitValue())
        assertNull(vm.transaction.value)
    }

    @Test
    fun `a send's result opened while the cutover state cannot be read shows dashj once it answers`() {
        // The send may have been dashj's, before the cutover, and the SDK may never record it.
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns null
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet
        val vm = newViewModel(cutOver = null)
        var reads = 0
        every { cutoverUiDataService.cutoverOwnershipCommittedOrNullBlocking() } answers {
            if (++reads == 1) null else false
        }

        vm.init(txId, awaitSdkRow = true)

        assertEquals(tx, vm.transaction.awaitValue())
    }

    @Test
    fun `a contact read that fails once is asked again`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail()
        val contact = DashPayProfile(userId = "contact-id", username = "alice", displayName = "Alice")
        var collections = 0
        // Room's flow queries again when collected again: the first query fails
        every { dashPayProfileDao.observeByUserId("contact-id") } returns kotlinx.coroutines.flow.flow {
            if (++collections == 1) throw IllegalStateException("db busy")
            emit(contact)
        }
        row.value = displayRow(statusText = "Sent", contactUserId = "contact-id")

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)

        val sheet = runBlocking { withTimeout(15_000) { vm.sdkTxSheet.first { it?.contact != null } } }
        assertEquals(contact, sheet?.contact)
    }

    @Test
    fun `the display cache's refresh signal re-reads a row whose change Room did not report`() {
        var stored = detail(L1TxUiStatus.PENDING)
        coEvery { sdkTxDetailProvider.load(txId.toString()) } answers { stored }
        coEvery { txDisplayCacheDao.getEntriesByIds(listOf(txId.toString())) } answers {
            listOf(displayRow(statusText = "Sent"))
        }

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        assertEquals(L1TxUiStatus.PENDING, vm.sdkTxDetail.awaitValue().status)

        // the row changed, but Room's tracker missed it: only the explicit signal says so
        stored = detail(L1TxUiStatus.INSTANT_LOCKED)
        refreshBus.signalChanged()

        runBlocking {
            withTimeout(10_000) { vm.sdkTxDetail.first { it?.status == L1TxUiStatus.INSTANT_LOCKED } }
        }
    }

    @Test
    fun `an SDK top-up's credited state follows the row, not only a changed detail`() {
        // Credits land after the lock and change nothing in the detail itself.
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail().copy(assetLockKind = AssetLockKind.TOPUP)
        every { topUpsDao.observe(txId) } returns flowOf(null)
        coEvery { assetLockKindResolver.kindFor(txId.toString()) } returns AssetLockKind.TOPUP
        var pending = true
        coEvery { sdkTopUpRecoveryService.isTopUpPending(txId.toString()) } answers { pending }

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        runBlocking { withTimeout(5_000) { vm.sdkTxSheet.first { it?.topUpCredited == false } } }

        pending = false // the recovery consumed the lock
        row.value = displayRow(statusText = "Sent")

        runBlocking { withTimeout(5_000) { vm.sdkTxSheet.first { it?.topUpCredited == true } } }
    }

    @Test
    fun `an SDK top-up's marker row reads as credited, a legacy row as its own state`() {
        coEvery { assetLockKindResolver.kindFor(txId.toString()) } returns AssetLockKind.TOPUP
        coEvery { sdkTopUpRecoveryService.isTopUpPending(txId.toString()) } returns false
        val vm = newViewModel(cutOver = true)

        // A stamped row is credited
        every { topUpsDao.observe(txId) } returns flowOf(TopUp(txId, "identity", creditedAt = 1L))
        assertEquals(true, runBlocking { vm.topUpCredited(txId) })

        // The marker an SDK top-up records, never stamped: the SDK holds its lock, so it decides
        every { topUpsDao.observe(txId) } returns flowOf(TopUp(txId, "identity"))
        coEvery { assetLockKindResolver.lockStatusFor(txId.toString()) } returns 3
        assertEquals(true, runBlocking { vm.topUpCredited(txId) })

        // A legacy top-up still waiting for its credit: no SDK lock, its row decides
        coEvery { assetLockKindResolver.lockStatusFor(txId.toString()) } returns null
        assertEquals(false, runBlocking { vm.topUpCredited(txId) })

        // An unreadable SDK store cannot tell: unknown, not pending
        coEvery { assetLockKindResolver.lockStatusFor(txId.toString()) } throws IllegalStateException("not up")
        assertEquals(null, runBlocking { vm.topUpCredited(txId) })
    }

    @Test
    fun `a top-up state that cannot be read yet is asked again without another change`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail().copy(assetLockKind = AssetLockKind.TOPUP)
        every { topUpsDao.observe(txId) } returns flowOf(null)
        coEvery { assetLockKindResolver.kindFor(txId.toString()) } returns AssetLockKind.TOPUP
        var reads = 0
        coEvery { sdkTopUpRecoveryService.isTopUpPending(txId.toString()) } answers {
            if (++reads == 1) null else false // the SDK was down for the first read
        }

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)

        runBlocking { withTimeout(5_000) { vm.topUpCreditedState.first { it == true } } }
    }

    @Test
    fun `a legacy top-up on the dashj sheet is pending, never credited, while the SDK cannot be read`() {
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        every { tx.type } returns Transaction.Type.TRANSACTION_ASSET_LOCK
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet
        every { topUpsDao.observe(txId) } returns flowOf(TopUp(txId, "identity"))
        coEvery { assetLockKindResolver.lockStatusFor(txId.toString()) } throws IllegalStateException("not up")

        val vm = newViewModel(cutOver = false)
        vm.init(txId)
        assertEquals(tx, vm.transaction.awaitValue())
        runBlocking { kotlinx.coroutines.delay(300) }

        // unknown: the sheet paints `== true`, so pending
        assertEquals(null, vm.topUpCreditedState.value)
    }

    @Test
    fun `a detail classified as a top-up only on a later read gets its credited state`() {
        var stored = detail() // not classified yet
        coEvery { sdkTxDetailProvider.load(txId.toString()) } answers { stored }
        every { topUpsDao.observe(txId) } returns flowOf(null)
        coEvery { assetLockKindResolver.kindFor(txId.toString()) } returns AssetLockKind.TOPUP
        coEvery { sdkTopUpRecoveryService.isTopUpPending(txId.toString()) } returns false

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        vm.sdkTxDetail.awaitValue()

        stored = detail().copy(assetLockKind = AssetLockKind.TOPUP)
        row.value = displayRow(statusText = "Sent") // the next read classifies it

        runBlocking { withTimeout(5_000) { vm.topUpCreditedState.first { it == true } } }
    }

    @Test
    fun `a credited top-up stays credited when a later read cannot tell`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail().copy(assetLockKind = AssetLockKind.TOPUP)
        every { topUpsDao.observe(txId) } returns flowOf(TopUp(txId, "identity"))
        coEvery { assetLockKindResolver.kindFor(txId.toString()) } returns AssetLockKind.TOPUP
        coEvery { assetLockKindResolver.lockStatusFor(txId.toString()) } returns 3
        coEvery { sdkTopUpRecoveryService.isTopUpPending(txId.toString()) } returns false

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        runBlocking { withTimeout(5_000) { vm.sdkTxSheet.first { it?.topUpCredited == true } } }

        coEvery { sdkTopUpRecoveryService.isTopUpPending(txId.toString()) } returns null // SDK down
        row.value = displayRow(statusText = "Sent") // a refresh
        runBlocking { kotlinx.coroutines.delay(500) }

        assertEquals(true, vm.sdkTxSheet.value?.topUpCredited)
    }

    @Test
    fun `a legacy top-up credited while its sheet is open shows as credited`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail().copy(assetLockKind = AssetLockKind.TOPUP)
        val topUpRow = MutableStateFlow<TopUp?>(TopUp(txId, "identity"))
        every { topUpsDao.observe(txId) } returns topUpRow
        coEvery { assetLockKindResolver.lockStatusFor(txId.toString()) } returns null

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)
        runBlocking { withTimeout(5_000) { vm.sdkTxSheet.first { it?.topUpCredited == false } } }

        topUpRow.value = TopUp(txId, "identity", creditedAt = 1L) // TopUpRepository stamps it

        runBlocking { withTimeout(5_000) { vm.sdkTxSheet.first { it?.topUpCredited == true } } }
    }

    @Test
    fun `after the cutover a sweep is shown from dashj while the SDK store cannot be read`() {
        // A paper-wallet sweep is signed into dashj: there is no SDK copy to wait for.
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns null
        coEvery { sdkTxDetailProvider.presenceOf(txId.toTxId()) } returns SdkTxPresence.UNAVAILABLE
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet

        val vm = newViewModel(cutOver = true)
        vm.init(txId, dashjAuthored = true)

        assertEquals(tx, vm.transaction.awaitValue())
    }

    @Test
    fun `after the cutover a transaction with no display row of its own shows its metadata's rate`() {
        // A CoinJoin group member: grouping replaces its own display row with the group's.
        assertMetadataRateShown(storedRate = "25.50")
    }

    @Test
    fun `a metadata rate stored by the older writer as smallest-unit digits reads the same`() {
        assertMetadataRateShown(storedRate = "2550000000")
    }

    private fun assertMetadataRateShown(storedRate: String) {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail()
        coEvery { transactionMetadataProvider.observeTransactionMetadata(txId.toTxId()) } returns flowOf(
            TransactionMetadata(
                txId = txId.toTxId(),
                timestamp = 1_700_000_000_000L,
                value = org.dash.wallet.common.money.Coin.valueOf(-100_226L),
                type = org.dash.wallet.common.transactions.TransactionCategory.Sent,
                currencyCode = "EUR",
                rate = storedRate
            )
        )

        val vm = newViewModel(cutOver = true)
        vm.init(txId, awaitSdkRow = true)

        val sheet = runBlocking { withTimeout(5_000) { vm.sdkTxSheet.first { it?.exchangeRate != null } } }
        assertEquals("EUR", sheet?.exchangeRate?.fiat?.currencyCode)
        // 25.50 EUR per DASH, in the eight-decimal smallest unit
        assertEquals(2_550_000_000L, sheet?.exchangeRate?.fiat?.value)
    }

    @Test
    fun `after the cutover the history sheet prefers the SDK detail over the dashj wallet`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns detail()

        val vm = newViewModel(cutOver = true)
        vm.init(txId)

        assertEquals(detail(), vm.sdkTxDetail.awaitValue())
        assertNull(vm.transaction.value)
        verify(exactly = 0) { walletData.wallet }
    }

    @Test
    fun `before the cutover the dashj wallet is read first, as before`() {
        val tx = mockk<Transaction>(relaxed = true)
        every { tx.txId } returns txId
        val wallet = mockk<Wallet>()
        every { wallet.getTransaction(txId) } returns tx
        every { walletData.wallet } returns wallet

        val vm = newViewModel(cutOver = false)
        vm.init(txId, awaitSdkRow = true)

        assertEquals(tx, vm.transaction.awaitValue())
        coVerify(exactly = 0) { sdkTxDetailProvider.load(any()) }
    }

    @Test
    fun `a refund with no metadata row is a transfer in, also when recognized with the sheet open`() {
        coEvery { sdkTxDetailProvider.load(txId.toString()) } returns
            detail().copy(netAmountDuffs = 100_000L, direction = L1TxUiDirection.INCOMING)
        var category: TaxCategory? = null
        coEvery { transactionMetadataProvider.getDefaultTaxCategory(txId.toTxId()) } answers { category }
        // no row, before the refund is recognized and after: the provider emits null each time
        val rowReads = MutableSharedFlow<TransactionMetadata?>(replay = 1)
        rowReads.tryEmit(null)
        coEvery { transactionMetadataProvider.observeTransactionMetadata(txId.toTxId()) } returns rowReads

        val vm = newViewModel(cutOver = true)
        vm.init(txId)
        fun awaitCategory(expected: TaxCategory?) = runBlocking {
            withTimeout(5_000) { vm.transactionMetadata.first { it.taxCategory == expected } }
        }
        assertEquals(TaxCategory.Income, awaitCategory(null).defaultTaxCategory)

        category = TaxCategory.TransferIn
        rowReads.tryEmit(null)
        awaitCategory(TaxCategory.TransferIn)

        // a tap moves on from what is shown; the row it creates holds only the user's choice
        vm.toggleTaxCategory()
        coVerify(timeout = 5_000) {
            transactionMetadataProvider.setTransactionTaxCategory(
                txId.toTxId(),
                TaxCategory.Income,
                any(),
                match { it.taxCategory == null }
            )
        }
    }
}
