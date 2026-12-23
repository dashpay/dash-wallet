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

package de.schildbach.wallet.ui.dashpay.user

import android.app.Application
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.AppenderBase
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.service.platform.IdentityRepositoryImpl
import de.schildbach.wallet.service.platform.PlatformService
import de.schildbach.wallet.service.platform.sdk.SdkDpnsSource
import de.schildbach.wallet.service.platform.sdk.SdkProfileQueries
import de.schildbach.wallet.service.platform.sdk.SdkProfileSource
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.dashpay.work.SendContactRequestOperation
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList

/**
 * MO-1248: closing a private payment's success screen opens the recipient's profile sheet from a
 * bare profile. Nothing that lookup logs, exception messages included, may say who was paid.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class PrivatePaymentProfileLogTest {
    private val username = "bobpaidprivately"
    private val userId = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"
    private val contractId = Identifier.from("Bwr4WHCPz5rFVAD87RqTs3izo4zpzwsEdKPWUT1NS1C7")
    private val profile = DashPayProfile(userId, username, displayName = "Bob The Payee")

    /** What the SDK and dashj put in a message: the input they were called with. */
    private val failure = IllegalStateException("lookup of $username ($userId) failed")

    private class Recorder : AppenderBase<ILoggingEvent>() {
        val lines = CopyOnWriteArrayList<String>()

        override fun append(event: ILoggingEvent) {
            // The mocking library logs every stubbed call with its arguments.
            if (event.loggerName.startsWith("io.mockk")) return
            lines += event.formattedMessage
            var thrown: IThrowableProxy? = event.throwableProxy
            while (thrown != null) {
                lines += thrown.message.orEmpty()
                thrown = thrown.cause
            }
        }
    }

    private val recorder = Recorder()
    private val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

    private val config = mockk<DashPayConfig>(relaxed = true) {
        coEvery { get(DashPayConfig.USE_KOTLIN_SDK_DPNS_READS) } returns true
    }
    private val usernameQueries = SdkUsernameQueries(
        mockk<SdkDpnsSource> { coEvery { resolve(any()) } throws failure },
        config,
        { contractId }
    )
    private val profileQueries = SdkProfileQueries(
        object : SdkProfileSource {
            override suspend fun searchProfiles(whereJson: String, orderByJson: String?, limit: Int): String? =
                throw failure
        },
        config,
        { contractId }
    )
    private val database = mockk<AppDatabase>(relaxed = true)
    private val platformService = mockk<PlatformService>(relaxed = true)
    private val platformRepo = PlatformRepo(
        walletApplication = mockk(relaxed = true),
        appDatabase = database,
        platform = platformService,
        dashPayConfig = config,
        sdkUsernameQueries = usernameQueries,
        sdkVotingQueries = mockk(relaxed = true),
        sdkProfileQueries = profileQueries,
        identityCreationStatus = mockk(relaxed = true),
        sdkIdentityQueries = mockk(relaxed = true)
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(SendContactRequestOperation.Companion)
        every { SendContactRequestOperation.hasActiveOperation(any(), any()) } returns false
        every { platformService.names } throws failure
        coEvery { database.dashPayProfileDao().loadByUserId(any()) } returns profile
        coEvery { database.dashPayProfileDao().loadByUsername(any()) } returns profile
        coEvery { database.dashPayContactRequestDao().loadToOthers(any()) } returns emptyList()
        coEvery { database.dashPayContactRequestDao().loadFromOthers(any()) } returns emptyList()
        recorder.context = rootLogger.loggerContext
        recorder.start()
        rootLogger.addAppender(recorder)
    }

    @After
    fun tearDown() {
        rootLogger.detachAppender(recorder)
        unmockkObject(SendContactRequestOperation.Companion)
        Dispatchers.resetMain()
    }

    private fun identityRepository(): IdentityRepositoryImpl {
        val identity = mockk<BlockchainIdentity>(relaxed = true) {
            every { uniqueIdString } returns userId
            every { getContactTransactions(any(), any()) } throws failure
        }
        val storage = mockk<BlockchainIdentityConfig>(relaxed = true) { every { observe() } returns emptyFlow() }
        return IdentityRepositoryImpl(
            walletApplication = mockk(relaxed = true),
            appDatabase = database,
            blockchainIdentityDataStorage = storage,
            walletDataProvider = mockk(relaxed = true),
            platformRepo = platformRepo,
            dashPayConfig = config,
            dashSystemService = mockk(relaxed = true),
            sdkUsernameQueries = usernameQueries,
            sdkProfileQueries = profileQueries,
            sdkIdentityQueries = mockk(relaxed = true)
        ).also { repository ->
            val field = IdentityRepositoryImpl::class.java.getDeclaredField("_blockchainIdentityFlow")
                .also { it.isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (field.get(repository) as MutableStateFlow<BlockchainIdentity?>).value = identity
        }
    }

    private fun openSheet() = DashPayUserBottomSheetViewModel(
        context = mockk(relaxed = true),
        platformSyncService = mockk(relaxed = true),
        analytics = mockk(relaxed = true),
        platformRepo = platformRepo,
        identityRepository = identityRepository(),
        dashSystemService = mockk(relaxed = true),
        walletData = mockk(relaxed = true) { every { observeMostRecentTransaction() } returns emptyFlow() },
        blockchainStateDao = mockk(relaxed = true) { every { observeState() } returns emptyFlow() },
        txDisplayCacheDao = mockk(relaxed = true) {
            every { observeByContactUserId(any()) } returns flowOf(emptyList())
            coEvery { getByContactUserId(any()) } returns emptyList()
        },
        displayCacheRefreshBus = DisplayCacheRefreshBus(),
        contactPayChoiceGate = mockk(relaxed = true) { every { observeEnabled() } returns flowOf(false) },
        sdkProfileQueries = profileQueries,
        externalSendService = mockk(relaxed = true) { every { observeHasIdentity() } returns flowOf(true) }
    ).apply { initUserData(UsernameSearchResult(username, profile, null, null)) }

    private suspend fun awaitLine(text: String) = withTimeout(10_000) {
        while (recorder.lines.none { text in it }) delay(10)
    }

    private fun assertNamesNobody() {
        val leaks = recorder.lines.filter { line ->
            listOf(username, userId, "Bob The Payee").any { it.lowercase() in line.lowercase() }
        }
        assertTrue("logged who was paid: $leaks", leaks.isEmpty())
    }

    @Test
    fun openingThePayeesProfile_logsNoRecipient() = runBlocking {
        openSheet()

        awaitLine("obtained local user data")
        awaitLine("SDK DPNS search failed")
        awaitLine("get single user failure")
        awaitLine("Failed to load Profile")
        awaitLine("getContactTransactions failed")
        assertNamesNobody()
    }

    @Test
    fun openingThePayeesProfile_withAnUnreadableLocalProfile_logsNoRecipient() = runBlocking {
        coEvery { database.dashPayProfileDao().loadByUsername(any()) } throws failure

        openSheet()

        awaitLine("failed to obtain local user data")
        awaitLine("Failed to load Profile")
        assertNamesNobody()
    }

    @Test
    fun theLookupsByIdAndTheProfileList_logNoRecipient() = runBlocking {
        assertNotNull(platformRepo.getLocalUserDataByUserId(userId))
        assertNull(profileQueries.getProfileDocumentsOrNull(listOf(Identifier.from(userId))))

        awaitLine("requesting local user data")
        awaitLine("SDK profile getList failed")
        assertNamesNobody()
    }
}
