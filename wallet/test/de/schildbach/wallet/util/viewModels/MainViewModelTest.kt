/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.util.viewModels

import android.os.Looper
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.lifecycle.MutableLiveData
import androidx.work.WorkManager
import de.schildbach.wallet.WalletApplication
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.Constants
import androidx.lifecycle.SavedStateHandle
import dagger.hilt.android.EntryPointAccessors
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.dao.DashPayProfileDao
import de.schildbach.wallet.database.dao.InvitationsDao
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.data.UsernameSortOrderBy
import de.schildbach.wallet.service.DeviceInfoProvider
import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.dao.UserAlertDao
import de.schildbach.wallet.database.dao.UsernameRequestDao
import de.schildbach.wallet.database.entity.BlockchainIdentityBaseData
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.security.BiometricHelper
import de.schildbach.wallet.service.TxDisplayCacheService
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.service.platform.PlatformService
import de.schildbach.wallet.service.platform.PlatformSyncService
import de.schildbach.wallet.ui.main.MainViewModel
import io.mockk.*
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertFalse
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import de.schildbach.wallet.transactions.TxFilterCategory
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import kotlinx.coroutines.test.*
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.money.MonetaryFormat
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.Configuration
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.Resource
import org.dash.wallet.common.data.SyncStage
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.services.RateRetrievalState
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.services.analytics.AnalyticsService
import org.dash.wallet.integrations.maya.api.DispatchingSwapProvider
import org.dash.wallet.integrations.maya.api.SwapProvider
import org.junit.Before
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.math.BigInteger
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class MainCoroutineRule(
    val testDispatcher: TestDispatcher = UnconfinedTestDispatcher()
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(testDispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

class MainViewModelTest {
    private val identityId = Sha256Hash.ZERO_HASH.toStringBase58()
    private val anotherIdentityId = Sha256Hash.wrap(BigInteger.ONE).toStringBase58()
    private val contactRequest = DashPayContactRequest(
        anotherIdentityId,
        identityId,
        0,
        ByteArray(32),
        0,
        0,
        0L,
        null,
        null
    )
    private val profile = DashPayProfile(
        anotherIdentityId,
        "another-user-1"
    )

    private val configMock = mockk<Configuration>()
    private val exchangeRatesMock = mockk<ExchangeRatesProvider>()
    private val walletApp = mockk<WalletApplication> {
        every { applicationContext } returns mockk()
        every { mainLooper } returns Looper.getMainLooper()
    }
    private val platformService = mockk<PlatformService> {
        coEvery { isPlatformAvailable() } returns false
    }
    private val platformSyncService = mockk<PlatformSyncService>()
    private val mockIdentityData = BlockchainIdentityBaseData(IdentityCreationState.NONE, null, null, null, null, false,null, false)
    private val blockchainIdentityConfigMock = mockk<BlockchainIdentityConfig> {
        coEvery { loadBase() } returns mockIdentityData
        every { observe() } returns flow { }
        every { observeBase() } returns MutableStateFlow(mockIdentityData)
        every { observe() } returns MutableStateFlow(
            BlockchainIdentityData(IdentityCreationState.NONE, null, null, null, null, false)
        )
        every { observe(BlockchainIdentityConfig.IDENTITY_ID) } returns MutableStateFlow(identityId)
    }
    private val dashPayProfileDaoMock = mockk<DashPayProfileDao> {
        every { observeByUserId(any()) } returns MutableStateFlow(null)
    }
    private val invitationsDaoMock = mockk<InvitationsDao> {
        coEvery { loadAll() } returns listOf()
    }
    private val usernameRequestDaoMock = mockk<UsernameRequestDao> {
        coEvery { getRequestsByNormalizedLabel(any()) } returns listOf()
    }
    private val userAgentDaoMock = mockk<UserAlertDao> {
        every { observe(any()) } returns flow { }
    }

    private val appDatabaseMock = mockk<AppDatabase> {
        every { dashPayProfileDao() } returns dashPayProfileDaoMock
        every { dashPayContactRequestDao() } returns mockk()
        every { invitationsDao() } returns invitationsDaoMock
        every { userAlertDao() } returns userAgentDaoMock
        every { transactionMetadataDocumentDao() } returns mockk()
        every { transactionMetadataCacheDao() } returns mockk()
    }
    private val workManagerMock = mockk<WorkManager> {
        every { getWorkInfosByTagLiveData(any()) } returns MutableLiveData(listOf())
        every { getWorkInfosByTagFlow(any()) } returns emptyFlow()
    }
    private val savedStateMock = mockk<SavedStateHandle>()

    private val analyticsService = mockk<AnalyticsService> {
        every { logError(any(), any()) } returns Unit
    }

    private val walletDataMock = mockk<WalletData> {
        every { wallet } returns null
        every { observeWalletReset() } returns MutableStateFlow(Unit)
    }

    private val blockchainStateMock = mockk<BlockchainStateProvider> {
    }

    private val transactionMetadataMock = mockk<TransactionMetadataProvider> {
        every { observePresentableMetadata() } returns MutableStateFlow(mapOf())
    }
    private val dashPayContactRequestDao = mockk<DashPayContactRequestDao>() {
        coEvery { loadFromOthers(identityId) } returns listOf(

        )
        every { observeReceivedRequestsCount(identityId) } returns MutableStateFlow(1)
    }
    private val mockDashPayConfig = mockk<DashPayConfig> {
        every { observe<Long>(any()) } returns MutableStateFlow(0L)
        every { observePreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) } returns MutableStateFlow(false)
        coEvery { areNotificationsDisabled() } returns false
    }

    private val uiConfigMock = mockk<WalletUIConfig> {
        every { observe(any<Preferences.Key<Boolean>>()) } returns MutableStateFlow(false)
        every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns MutableStateFlow("USD")
        every { observePreservingErrors(any<Preferences.Key<Boolean>>()) } returns MutableStateFlow(false)
        every { observeAdvancedMode() } returns MutableStateFlow(false)
    }

    private val identityRepository = mockk<IdentityRepository>() {
        every { observeContacts("", UsernameSortOrderBy.LAST_ACTIVITY, false) } returns MutableStateFlow(
            listOf(
                UsernameSearchResult(
                    "username",
                    profile,
                    null,
                    contactRequest
                )
            )
        )
    }

    private val platformRepo = mockk<PlatformRepo>() {

    }

    private val txDisplayCacheService = mockk<TxDisplayCacheService>(relaxed = true)
    /**
     * The engine-agnostic sync seam. The ViewModel no longer knows which L1
     * engine produced the status — see [de.schildbach.wallet.service.L1SyncStatusService].
     */
    private val syncStatusFlow =
        MutableStateFlow(de.schildbach.wallet.service.L1SyncUiStatus())
    private val l1SyncStatusService = mockk<de.schildbach.wallet.service.L1SyncStatusService> {
        every { status } returns syncStatusFlow
        every { sdkScanCaughtUp } returns MutableStateFlow(false)
    }
    // Post-upgrade mixed-funds prompt: no CoinJoin funds in these fixtures
    // and nothing in flight, so the startup collector never fires and the
    // watcher re-arm is a no-op.
    private val coinJoinFundsMigrationService =
        mockk<de.schildbach.wallet.service.platform.sdk.CoinJoinFundsMigrationService> {
            coEvery { shouldPrompt() } returns false
            coEvery { inFlightMigration() } returns null
            coEvery { shouldPresentPrompt() } returns false
            every { startInFlightWatcherIfNeeded() } returns Unit
        }
    // Application-scoped owner of the bell badge; the ViewModel only reads its
    // StateFlow and asks for a refresh, so a relaxed mock with an empty count is enough.
    private val contactRequestNotificationService =
        mockk<de.schildbach.wallet.service.platform.ContactRequestNotificationService>(relaxed = true) {
            every { unseenNotificationCount } returns MutableStateFlow(0)
        }
    private val biometricHelper = mockk<BiometricHelper>()
    private val deviceInfoProvider = mockk<DeviceInfoProvider>()
    private val swapProvider = mockk<DispatchingSwapProvider>()
    private val sdkBindRetryService = mockk<de.schildbach.wallet.service.platform.sdk.SdkBindRetryService> {
        every { blocker } returns kotlinx.coroutines.flow.MutableStateFlow(null)
    }
    private val shieldedBalanceService =
        mockk<de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService>(relaxed = true)
    private val usernamePayMarker = de.schildbach.wallet.ui.payments.username.FakeInFlightMarker()
    private var usernamePayExecutor = newUsernamePayExecutor()

    private fun newUsernamePayExecutor() = de.schildbach.wallet.ui.payments.username.UsernamePayExecutor(
        { de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult.Sent },
        usernamePayMarker,
        kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher())
    )
    @get:Rule
    var rule: TestRule = InstantTaskExecutorRule()

    @get:Rule
    val coroutineRule = MainCoroutineRule()

    @Before
    fun setup() {
        every { configMock.format } returns MonetaryFormat()
        every { configMock.registerOnSharedPreferenceChangeListener(any()) } just runs
        every { configMock.isRestoringBackup } returns false

        every { blockchainStateMock.observeState() } returns flow { BlockchainState() }
        every { blockchainStateMock.observeSyncStage() } returns MutableStateFlow(SyncStage.BLOCKS)
        // Self-healing Platform-availability poll in MainViewModel.init calls this.
        coEvery { platformService.isPlatformAvailable() } returns true
        every { exchangeRatesMock.observeExchangeRate(any()) } returns flow { ExchangeRate("USD", "100") }
        every { walletDataMock.observeTotalBalance() } returns flow { Coin.COIN }
        every { walletDataMock.observeMostRecentTransaction() } returns flow {
            Transaction(
                TestNet3Params.get(),
                Constants.HEX.decode(
                    "01000000013511fbb91663e90da67107e1510521440a9bf73878e45549ac169c7cd30c826e010000006a473044022048edae0ab0abcb736ca1a8702c2e99673d7958f4661a4858f437b03a359c0375022023f4a45b8817d9fcdad073cfb43320eae7e064a7873564e4cbc8853da548321a01210359c815be43ce68de8188f02b1b3ecb589fb8facdc2d694104a13bb2a2055f5ceffffffff0240420f00000000001976a9148017fd8d70d8d4b8ddb289bb73bcc0522bc06e0888acb9456900000000001976a914c9e6676121e9f38c7136188301a95d800ceade6588ac00000000" // ktlint-disable max-line-length
                ),
                0
            )
        }
        every { walletDataMock.observeMostRecentTransaction() } returns flow {
            Transaction(
                TestNet3Params.get(),
                Constants.HEX.decode(
                    "01000000013511fbb91663e90da67107e1510521440a9bf73878e45549ac169c7cd30c826e010000006a473044022048edae0ab0abcb736ca1a8702c2e99673d7958f4661a4858f437b03a359c0375022023f4a45b8817d9fcdad073cfb43320eae7e064a7873564e4cbc8853da548321a01210359c815be43ce68de8188f02b1b3ecb589fb8facdc2d694104a13bb2a2055f5ceffffffff0240420f00000000001976a9148017fd8d70d8d4b8ddb289bb73bcc0522bc06e0888acb9456900000000001976a914c9e6676121e9f38c7136188301a95d800ceade6588ac00000000" // ktlint-disable max-line-length
                ),
                0
            )
        }
        every { exchangeRatesMock.observeStaleRates(any()) } returns flow { RateRetrievalState(false, false, false) }
        mockkStatic(WalletApplication::class)
        every { WalletApplication.getInstance() } returns walletApp

        val mockPlatformRepoEntryPoint = mockk<PlatformRepo.PlatformRepoEntryPoint> {
            every { provideAppDatabase() } returns appDatabaseMock
        }
        mockkStatic(EntryPointAccessors::class)
        every {
            EntryPointAccessors.fromApplication(walletApp, PlatformRepo.PlatformRepoEntryPoint::class.java)
        } returns mockPlatformRepoEntryPoint

        mockkObject(PlatformRepo.Companion)
        //every { PlatformRepo.Companion.getInstance() } returns mockk {
        //    every { walletApplication } returns walletApp
        //}

        mockkStatic(WorkManager::class)
        every { WorkManager.getInstance(any()) } returns workManagerMock
        every { savedStateMock.remove<Any>(any()) } returns null
    }

    @Test(timeout = 1000)
    fun observeBlockchainState_replaying_notSynced() {
        every { blockchainStateMock.observeState() } returns MutableStateFlow(BlockchainState(replaying = true))

        val viewModel = spyk(
            MainViewModel(
                analyticsService,
                configMock,
                uiConfigMock,
                exchangeRatesMock,
                walletDataMock,
                walletApp,
                identityRepository,
                platformRepo,
                platformService,
                platformSyncService,
                blockchainIdentityConfigMock,
                savedStateMock,
                blockchainStateMock,
                biometricHelper,
                deviceInfoProvider,
                invitationsDaoMock,
                usernameRequestDaoMock,
                userAgentDaoMock,
                dashPayProfileDaoMock,
                mockDashPayConfig,
                dashPayContactRequestDao,
                txDisplayCacheService,
                coinJoinFundsMigrationService,
                l1SyncStatusService,
                contactRequestNotificationService,
                swapProvider,
                sdkBindRetryService,
                shieldedBalanceService,
                usernamePayExecutor
            )
        )

        runBlocking(viewModel.viewModelScope.coroutineContext) {
            assertEquals(false, viewModel.isBlockchainSynced.value)
            assertEquals(false, viewModel.isBlockchainSyncFailed.value)
        }
    }

    @Test
    @Ignore("Unreliable test. Needs investigating")
    fun observeBlockchainState_progress100percent_synced() {
        val state = BlockchainState().apply { replaying = false; percentageSync = 100 }
        every { blockchainStateMock.observeState() } returns MutableStateFlow(state)
        val viewModel = spyk(
            MainViewModel(
                analyticsService,
                configMock,
                uiConfigMock,
                exchangeRatesMock,
                walletDataMock,
                walletApp,
                identityRepository,
                platformRepo,
                platformService,
                platformSyncService,
                blockchainIdentityConfigMock,
                savedStateMock,
                blockchainStateMock,
                biometricHelper,
                deviceInfoProvider,
                invitationsDaoMock,
                usernameRequestDaoMock,
                userAgentDaoMock,
                dashPayProfileDaoMock,
                mockDashPayConfig,
                dashPayContactRequestDao,
                txDisplayCacheService,
                coinJoinFundsMigrationService,
                l1SyncStatusService,
                contactRequestNotificationService,
                swapProvider,
                sdkBindRetryService,
                shieldedBalanceService,
                usernamePayExecutor
            )
        )

        runBlocking(viewModel.viewModelScope.coroutineContext) {
            assertEquals(true, viewModel.isBlockchainSynced.value)
            assertEquals(false, viewModel.isBlockchainSyncFailed.value)
        }
    }

    /**
     * ANR regression guard.
     *
     * A mainnet tester restoring a large CoinJoin wallet hit the system ANR dialog
     * repeatedly — about every 8 seconds, for the whole sync, stopping only when the
     * sync finished.
     *
     * The `blockchain_state` row is rewritten roughly once a SECOND for the whole
     * duration of a sync (`SdkBlockchainStateService` polls the L1 progress feed at 1 Hz
     * and `BlockchainStateDataProvider.updateSdkBlockchainState` saves the row), so
     * every collector of `BlockchainStateProvider.observeState()` runs at ~1 Hz while
     * syncing. `launchIn(viewModelScope)` collects on `Dispatchers.Main.immediate`, and
     * the collector used to read `walletData.wallet.lastBlockSeenHeight` there.
     *
     * That dashj accessor takes the wallet lock, which is a FAIR
     * `ReentrantReadWriteLock` (`org.bitcoinj.utils.Threading.readWriteLock` builds it
     * with `fair = true`), so a reader queues strictly FIFO behind every pending writer.
     * During a sync the write lock is held for many seconds at a time by
     * `Wallet.saveToFileStream` — the 5s autosave serializes the entire wallet protobuf,
     * every transaction and every CoinJoin keychain key. On a ~100k-transaction wallet
     * the main thread therefore parked past the 5s ANR threshold once per emission.
     *
     * So: the dashj wallet must never be touched on the main dispatcher's thread, either
     * from the 1 Hz collector or from a property initializer (the ViewModel is
     * constructed on the main thread from `MainActivity.onCreate`, while the lock screen
     * is drawing). `MainCoroutineRule` installs an `UnconfinedTestDispatcher` as Main,
     * which runs on this JUnit thread — so any access recorded on this thread is an
     * access that would happen on the real main thread in production.
     */
    /**
     * Privacy regression guard (MO-1107).
     *
     * [MainViewModel.hideBalance] used to be shared with
     * `SharingStarted.WhileSubscribed(5000)`: the upstream `combine` only ran while at
     * least one screen was actively collecting it, so its cached `.value` could freeze
     * stale once every collector went away (e.g. the user navigated off both Home and
     * More for 5+ seconds). A later preference change made with no active collector —
     * like enabling Autohide Balance from Settings → Security while no balance screen
     * is on screen — would not reach `.value` until something re-subscribed, so a
     * fresh collector's first emission replayed the stale value and briefly rendered a
     * real amount instead of the just-enabled hidden state.
     *
     * `Eagerly` keeps the upstream collected for the lifetime of the activity-scoped
     * `viewModelScope`, so `.value` is always current even with zero collectors. This
     * test never collects [MainViewModel.hideBalance] itself — it only flips the
     * preference and reads `.value` — so it fails under `WhileSubscribed` and passes
     * under `Eagerly`.
     */
    @Test(timeout = 1000)
    fun `hideBalance value is current even with no active collector`() {
        val autoHideBalance = MutableStateFlow(false)
        every { uiConfigMock.observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns autoHideBalance

        val viewModel = MainViewModel(
            analyticsService,
            configMock,
            uiConfigMock,
            exchangeRatesMock,
            walletDataMock,
            walletApp,
            identityRepository,
            platformRepo,
            platformService,
            platformSyncService,
            blockchainIdentityConfigMock,
            savedStateMock,
            blockchainStateMock,
            biometricHelper,
            deviceInfoProvider,
            invitationsDaoMock,
            usernameRequestDaoMock,
            userAgentDaoMock,
            dashPayProfileDaoMock,
            mockDashPayConfig,
            dashPayContactRequestDao,
            txDisplayCacheService,
            coinJoinFundsMigrationService,
            l1SyncStatusService,
            contactRequestNotificationService,
            swapProvider,
            sdkBindRetryService,
            shieldedBalanceService,
            usernamePayExecutor
        )

        assertEquals(false, viewModel.hideBalance.value)

        autoHideBalance.value = true

        assertEquals(true, viewModel.hideBalance.value)
    }

    /**
     * Privacy regression guard (MO-1107), companion to the test above.
     *
     * `observe()`'s own IOException rescue ([org.dash.wallet.common.data.BaseConfig.data])
     * emits [kotlinx.coroutines.flow.emptyPreferences] once and then completes the flow —
     * harmless under the old `WhileSubscribed(5000)` sharing (the next resubscribe restarts
     * it), but under `Eagerly`'s one-shot collection a completed upstream would freeze
     * [MainViewModel.hideBalance] forever at whatever it last held, including a real,
     * unmasked `false`. [MainViewModel] reads [WalletUIConfig.AUTO_HIDE_BALANCE] through
     * `observePreservingErrors` (lets the failure through as a real exception instead of
     * swallowing it) with a `retryWhen` that fails closed and keeps retrying — the same
     * shape as `homeShieldedBalanceFlow`
     * (see `de.schildbach.wallet.ui.main.HomeShieldedBalanceTest.anUnreadableFlag_isPending_notZero_andRecovers`).
     * This stubs a real value followed by a read failure and asserts the result is the
     * fail-closed `true`, not the stale `false` frozen in place.
     */
    @Test(timeout = 1000)
    fun `hideBalance fails closed, not frozen unmasked, when the preference read fails`() {
        val autoHideBalance = kotlinx.coroutines.flow.flow {
            emit(false)
            throw java.io.IOException("datastore unreadable")
        }
        every { uiConfigMock.observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns autoHideBalance

        val viewModel = MainViewModel(
            analyticsService,
            configMock,
            uiConfigMock,
            exchangeRatesMock,
            walletDataMock,
            walletApp,
            identityRepository,
            platformRepo,
            platformService,
            platformSyncService,
            blockchainIdentityConfigMock,
            savedStateMock,
            blockchainStateMock,
            biometricHelper,
            deviceInfoProvider,
            invitationsDaoMock,
            usernameRequestDaoMock,
            userAgentDaoMock,
            dashPayProfileDaoMock,
            mockDashPayConfig,
            dashPayContactRequestDao,
            txDisplayCacheService,
            coinJoinFundsMigrationService,
            l1SyncStatusService,
            contactRequestNotificationService,
            swapProvider,
            sdkBindRetryService,
            shieldedBalanceService,
            usernamePayExecutor
        )

        assertEquals(true, viewModel.hideBalance.value)
    }

    /**
     * [MainViewModel.advancedMode] is what a Home scan of an identity ID routes on: it must
     * start as basic mode before the read lands and then mirror the saved setting,
     * including a later change, without anyone collecting it (Eagerly).
     */
    @Test(timeout = 1000)
    fun `advancedMode starts basic, then mirrors the saved setting`() {
        val saved = MutableStateFlow(false)
        every { uiConfigMock.observeAdvancedMode() } returns saved

        val viewModel = MainViewModel(
            analyticsService,
            configMock,
            uiConfigMock,
            exchangeRatesMock,
            walletDataMock,
            walletApp,
            identityRepository,
            platformRepo,
            platformService,
            platformSyncService,
            blockchainIdentityConfigMock,
            savedStateMock,
            blockchainStateMock,
            biometricHelper,
            deviceInfoProvider,
            invitationsDaoMock,
            usernameRequestDaoMock,
            userAgentDaoMock,
            dashPayProfileDaoMock,
            mockDashPayConfig,
            dashPayContactRequestDao,
            txDisplayCacheService,
            coinJoinFundsMigrationService,
            l1SyncStatusService,
            contactRequestNotificationService,
            swapProvider,
            sdkBindRetryService,
            shieldedBalanceService,
            usernamePayExecutor
        )

        assertEquals(false, viewModel.advancedMode.value)
        saved.value = true
        assertEquals(true, viewModel.advancedMode.value)
        saved.value = false
        assertEquals(false, viewModel.advancedMode.value)
    }

    /**
     * A Home scan routes on [MainViewModel.readAdvancedMode]: while the setting's first read has
     * not landed, [MainViewModel.advancedMode] still holds its initial false, and the scan
     * must wait for the stored value instead of routing on that.
     */
    @Test(timeout = 5000)
    fun `readAdvancedMode waits for the stored setting, not the cached initial value`() = runBlocking {
        val readLands = kotlinx.coroutines.CompletableDeferred<Unit>()
        every { uiConfigMock.observeAdvancedMode() } returns flow {
            readLands.await()
            emit(true)
        }

        val viewModel = MainViewModel(
            analyticsService,
            configMock,
            uiConfigMock,
            exchangeRatesMock,
            walletDataMock,
            walletApp,
            identityRepository,
            platformRepo,
            platformService,
            platformSyncService,
            blockchainIdentityConfigMock,
            savedStateMock,
            blockchainStateMock,
            biometricHelper,
            deviceInfoProvider,
            invitationsDaoMock,
            usernameRequestDaoMock,
            userAgentDaoMock,
            dashPayProfileDaoMock,
            mockDashPayConfig,
            dashPayContactRequestDao,
            txDisplayCacheService,
            coinJoinFundsMigrationService,
            l1SyncStatusService,
            contactRequestNotificationService,
            swapProvider,
            sdkBindRetryService,
            shieldedBalanceService,
            usernamePayExecutor
        )

        assertEquals("not read yet", false, viewModel.advancedMode.value)
        val read = async { viewModel.readAdvancedMode() }
        yield()
        assertFalse("waits for the read", read.isCompleted)
        readLands.complete(Unit)
        assertEquals(true, read.await())
    }

    /**
     * Companion to the fail-closed test above: pins the *recovery* half of the same
     * contract. `retryWhen` must resubscribe to the upstream read after failing closed,
     * not just fail closed once and complete — a regression that swapped it for
     * `catch { emit(true) }` (which fails closed but then completes the flow) would still
     * pass the fail-closed test above while leaving [MainViewModel.hideBalance] frozen at
     * `true` forever, never un-hiding once the preference becomes readable again.
     */
    @Test(timeout = 1000)
    fun `hideBalance fails closed, then recovers once a later read succeeds`() {
        var reads = 0
        val autoHideBalance = kotlinx.coroutines.flow.flow {
            if (reads++ == 0) {
                emit(false)
                throw java.io.IOException("datastore unreadable")
            } else {
                emit(false)
            }
        }
        every { uiConfigMock.observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns autoHideBalance

        val viewModel = MainViewModel(
            analyticsService,
            configMock,
            uiConfigMock,
            exchangeRatesMock,
            walletDataMock,
            walletApp,
            identityRepository,
            platformRepo,
            platformService,
            platformSyncService,
            blockchainIdentityConfigMock,
            savedStateMock,
            blockchainStateMock,
            biometricHelper,
            deviceInfoProvider,
            invitationsDaoMock,
            usernameRequestDaoMock,
            userAgentDaoMock,
            dashPayProfileDaoMock,
            mockDashPayConfig,
            dashPayContactRequestDao,
            txDisplayCacheService,
            coinJoinFundsMigrationService,
            l1SyncStatusService,
            contactRequestNotificationService,
            swapProvider,
            sdkBindRetryService,
            shieldedBalanceService,
            usernamePayExecutor
        )

        assertEquals(true, viewModel.hideBalance.value)

        coroutineRule.testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(false, viewModel.hideBalance.value)
    }

    @Test(timeout = 10_000)
    fun `dashj wallet is never accessed on the main dispatcher thread`() {
        val mainThread = Thread.currentThread()
        val accessThreads = Collections.synchronizedList(mutableListOf<Thread>())
        val accessed = CountDownLatch(1)

        // Re-stub the `wallet` getter to record which thread reads it. Returning null
        // keeps every existing collector on its null-safe path.
        every { walletDataMock.wallet } answers {
            accessThreads.add(Thread.currentThread())
            accessed.countDown()
            null
        }

        val state = BlockchainState().apply { replaying = false; percentageSync = 42 }
        every { blockchainStateMock.observeState() } returns MutableStateFlow(state)

        MainViewModel(
            analyticsService,
            configMock,
            uiConfigMock,
            exchangeRatesMock,
            walletDataMock,
            walletApp,
            identityRepository,
            platformRepo,
            platformService,
            platformSyncService,
            blockchainIdentityConfigMock,
            savedStateMock,
            blockchainStateMock,
            biometricHelper,
            deviceInfoProvider,
            invitationsDaoMock,
            usernameRequestDaoMock,
            userAgentDaoMock,
            dashPayProfileDaoMock,
            mockDashPayConfig,
            dashPayContactRequestDao,
            txDisplayCacheService,
            coinJoinFundsMigrationService,
            l1SyncStatusService,
            contactRequestNotificationService,
            swapProvider,
            sdkBindRetryService,
            shieldedBalanceService,
            usernamePayExecutor
        )

        // The collector is expected to reach the wallet on a background dispatcher.
        // If it never does at all the assertion below still holds, so a timeout here is
        // not a failure — it just means nothing read the wallet.
        accessed.await(5, TimeUnit.SECONDS)

        val onMain = accessThreads.filter { it === mainThread }
        assertTrue(
            "walletData.wallet was read ${onMain.size} time(s) on the main dispatcher " +
                "thread (${mainThread.name}). Every dashj wallet accessor takes the fair " +
                "wallet lock, which during a sync is held for seconds at a time by the " +
                "autosave protobuf serializer — on a large CoinJoin wallet that is a " +
                "repeating ANR. Keep the blockchain-state collector on flowOn(" +
                "Dispatchers.IO) and keep property initializers off the wallet.",
            onMain.isEmpty()
        )
    }

    private fun newViewModel() = MainViewModel(
        analyticsService,
        configMock,
        uiConfigMock,
        exchangeRatesMock,
        walletDataMock,
        walletApp,
        identityRepository,
        platformRepo,
        platformService,
        platformSyncService,
        blockchainIdentityConfigMock,
        savedStateMock,
        blockchainStateMock,
        biometricHelper,
        deviceInfoProvider,
        invitationsDaoMock,
        usernameRequestDaoMock,
        userAgentDaoMock,
        dashPayProfileDaoMock,
        mockDashPayConfig,
        dashPayContactRequestDao,
        txDisplayCacheService,
        coinJoinFundsMigrationService,
        l1SyncStatusService,
        contactRequestNotificationService,
        swapProvider,
        sdkBindRetryService,
        shieldedBalanceService,
        usernamePayExecutor
    )

    /**
     * A username payment a previous process left in flight is surfaced at launch (without the
     * pay flow), and the launch notice's Close acknowledges it once: the marker is cleared and
     * the pay flow, opened afterwards, shows nothing.
     */
    @Test(timeout = 5000)
    fun `an interrupted username payment is surfaced at launch and acknowledged there once`() = runBlocking {
        usernamePayMarker.set = true
        usernamePayExecutor = newUsernamePayExecutor()
        val viewModel = newViewModel()

        assertTrue(viewModel.isUsernamePayInterrupted)
        assertTrue(viewModel.usernamePayInterrupted.first())

        viewModel.acknowledgeUsernamePayInterrupted()
        assertFalse(viewModel.isUsernamePayInterrupted)
        assertFalse(viewModel.usernamePayInterrupted.first())
        assertFalse(usernamePayMarker.set)
        assertEquals(
            de.schildbach.wallet.ui.payments.username.UsernamePayExecution.Idle,
            usernamePayExecutor.state.value
        )
        // The pay flow reads the same executor: no "status unknown" overlay a second time.
        assertEquals(
            de.schildbach.wallet.ui.payments.username.UsernamePayStatus.Idle,
            de.schildbach.wallet.ui.payments.username.usernamePayStatusOf(usernamePayExecutor.state.value)
        )
        // A second acknowledgement (e.g. a stale copy of the notice) changes nothing.
        viewModel.acknowledgeUsernamePayInterrupted()
        assertEquals(listOf(false), usernamePayMarker.writes)
    }

    /** An unreadable marker is surfaced at launch as an interruption, never read as "nothing in flight". */
    @Test(timeout = 5000)
    fun `an unreadable username payment marker is surfaced at launch`() = runBlocking {
        usernamePayMarker.failReads = true
        usernamePayExecutor = newUsernamePayExecutor()
        val viewModel = newViewModel()

        assertTrue(viewModel.isUsernamePayInterrupted)
    }

    /** No payment in flight: nothing is surfaced at launch. */
    @Test(timeout = 5000)
    fun `no username payment in flight surfaces nothing at launch`() = runBlocking {
        val viewModel = newViewModel()

        assertFalse(viewModel.isUsernamePayInterrupted)
        assertFalse(viewModel.usernamePayInterrupted.first())
    }

    /**
     * The Home filter: starts unfiltered (nothing restored from saved state), takes the
     * Rewards/Masternode gates from the history, and hands every selection's query mask
     * to the history service as it changes — Only, toggle, the last-box rule and All.
     */
    @Test(timeout = 5000)
    fun `transaction filter starts unfiltered, follows the gates and applies each change live`() = runBlocking {
        val gates = MutableStateFlow(de.schildbach.wallet.transactions.TxFilterGates())
        every { txDisplayCacheService.observeFilterGates() } returns gates
        every { analyticsService.logEvent(any(), any()) } returns Unit

        val viewModel = newViewModel()
        // The filter an earlier version saved is dropped, never read back.
        io.mockk.verify { savedStateMock.remove<Any>("tx_direction") }
        io.mockk.verify(exactly = 0) { savedStateMock.get<Any>("tx_direction") }
        io.mockk.verify { txDisplayCacheService.setFilter(0) }
        assertTrue(viewModel.txFilterState.value.allSelected)

        gates.value = de.schildbach.wallet.transactions.TxFilterGates(hasRewards = true, hasMasternode = false)
        kotlinx.coroutines.withTimeout(4000) { viewModel.txFilterState.first { it.gates.hasRewards } }
        assertEquals(
            listOf(
                TxFilterCategory.SENT, TxFilterCategory.RECEIVED, TxFilterCategory.REWARDS,
                TxFilterCategory.GIFT_CARD, TxFilterCategory.SHIELDED_SENT, TxFilterCategory.SHIELDED_RECEIVED
            ),
            viewModel.txFilterState.value.offered
        )
        // "All" keeps covering the newly offered row.
        assertTrue(viewModel.txFilterState.value.allSelected)

        viewModel.selectOnlyTxFilter(TxFilterCategory.REWARDS)
        io.mockk.verify { txDisplayCacheService.setFilter(TxDisplayCacheEntry.FLAG_REWARDS) }
        // A gated category is never named to analytics: it would reveal the history.
        io.mockk.verify {
            analyticsService.logEvent(
                org.dash.wallet.common.services.analytics.AnalyticsConstants.Home.TRANSACTION_FILTER,
                mapOf(org.dash.wallet.common.services.analytics.AnalyticsConstants.Parameter.VALUE to "multiple")
            )
        }

        // The last checked box stays checked: no change, no new mask.
        viewModel.toggleTxFilter(TxFilterCategory.REWARDS)
        assertEquals(setOf(TxFilterCategory.REWARDS), viewModel.txFilterState.value.selected)

        viewModel.toggleTxFilter(TxFilterCategory.SHIELDED_SENT)
        io.mockk.verify {
            txDisplayCacheService.setFilter(TxDisplayCacheEntry.FLAG_REWARDS or TxDisplayCacheEntry.FLAG_SHIELDED_SENT)
        }

        viewModel.selectAllTxFilters()
        assertTrue(viewModel.txFilterState.value.allSelected)
        io.mockk.verify(exactly = 2) { txDisplayCacheService.setFilter(0) }
    }
}
