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

import androidx.lifecycle.SavedStateHandle
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.Bech32m
import de.schildbach.wallet.service.platform.sdk.CORE_MIN_IDENTITY_TOP_UP_DUFFS
import de.schildbach.wallet.service.platform.sdk.CORE_PAYMENT_DUST_LIMIT_DUFFS
import de.schildbach.wallet.service.platform.sdk.CORE_PAYMENT_LEAST_FEE_DUFFS
import de.schildbach.wallet.service.platform.sdk.ContactAddressAlreadyPaidException
import de.schildbach.wallet.service.platform.sdk.ContactAddressSource
import de.schildbach.wallet.service.platform.sdk.ContactPaymentAddress
import de.schildbach.wallet.service.platform.sdk.ContactPaymentNotRecordableException
import de.schildbach.wallet.service.platform.sdk.ContactPaymentTarget
import de.schildbach.wallet.service.platform.sdk.ContactSendSignals
import de.schildbach.wallet.service.platform.sdk.CoreTopUpRoute
import de.schildbach.wallet.service.platform.sdk.DestinationParse
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.ExternalSendServiceImpl
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.IdentityResolution
import de.schildbach.wallet.service.platform.sdk.NotSentReason
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendDestination
import de.schildbach.wallet.service.platform.sdk.SendSupport
import de.schildbach.wallet.service.platform.sdk.sendAllFeeReserveDuffs
import de.schildbach.wallet.service.platform.sdk.useSdkWithdrawalCoreFeeRate
import de.schildbach.wallet.service.platform.sdk.withdrawalCoreFeeDuffs
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.shielded.toKeypadString
import de.schildbach.wallet_test.R
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.bitcoinj.core.Address
import org.bitcoinj.core.ECKey
import org.bitcoinj.params.TestNet3Params
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.payments.parsers.Base58
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalSendViewModelTest {

    private val network = AddressNetwork.DASH_TESTNET
    private val hash20 = ByteArray(20) { (it + 1).toByte() }
    private val coreAddress = Base58.encodeChecked(network.addressHeader, hash20)
    private val mainnetCoreAddress = Base58.encodeChecked(AddressNetwork.DASH_MAINNET.addressHeader, hash20)
    private val platformAddress = requireNotNull(Bech32m.encode("tdash", byteArrayOf(0xb0.toByte()) + hash20))

    /** A P2SH Platform address: the one destination Core cannot pay (P2PKH-only funding). */
    private val platformP2shAddress = requireNotNull(Bech32m.encode("tdash", byteArrayOf(0x80.toByte()) + hash20))
    private val shieldedAddress =
        requireNotNull(Bech32m.encode("tdash", byteArrayOf(0x10) + ByteArray(43) { (it * 3 + 7).toByte() }))
    private val identityId = Base58.encode(ByteArray(32) { (255 - it).toByte() })
    private val mainnetPlatformAddress = requireNotNull(Bech32m.encode("dash", byteArrayOf(0xb0.toByte()) + hash20))
    private val mainnetShieldedAddress =
        requireNotNull(Bech32m.encode("dash", byteArrayOf(0x10) + ByteArray(43) { (it * 3 + 7).toByte() }))

    private val oneDash = Dash.COIN
    private val twoDash = Dash.COIN * 2L

    /** A fake service: every answer is a field the test sets; every send is recorded. */
    private class FakeService : ExternalSendService {
        val balances = SendBalance.entries.associateWith { MutableStateFlow<Dash?>(null) }
        val hasIdentity = MutableStateFlow<Boolean?>(false)
        var ownIdentity: Boolean? = false
        var resolution: IdentityResolution = IdentityResolution.Found("alice")
        var fee: FeeEstimate? = null
        val max = mutableMapOf<SendBalance, Dash?>()

        /** When set for a source, its [maxSendable] suspends on it (a slow Max read). */
        val maxGates = mutableMapOf<SendBalance, CompletableDeferred<Unit>>()
        var sendGate: CompletableDeferred<ExternalSendResult>? = null
        var sendResult: ExternalSendResult = ExternalSendResult.Sent(null)
        val sends = mutableListOf<ExternalSendRequest>()
        var walletId: String? = WALLET_A

        override fun currentWalletIdOrNull(): String? = walletId
        override fun observeBalance(source: SendBalance): Flow<Dash?> = balances.getValue(source)
        override fun observeHasIdentity(): Flow<Boolean?> = hasIdentity
        override suspend fun isOwnIdentity(identityIdBase58: String): Boolean? = ownIdentity
        override suspend fun resolveIdentity(identityIdBase58: String): IdentityResolution = resolution

        var topUpRoute: CoreTopUpRoute = CoreTopUpRoute.NEW_LOCK

        /** When set for an identity, [coreTopUpRoute] answers from it (a slow lock lookup). */
        val topUpRouteGates = mutableMapOf<String, CompletableDeferred<CoreTopUpRoute>>()
        val topUpRouteReads = mutableListOf<String>()
        override suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute {
            topUpRouteReads += identityIdBase58
            return topUpRouteGates[identityIdBase58]?.await() ?: topUpRoute
        }
        /** When set, [estimateFee] suspends on it (a slow fee read). */
        var feeGate: CompletableDeferred<Unit>? = null
        var lastFeeIsMax: Boolean? = null
        var feeReads = 0
        override suspend fun estimateFee(source: SendBalance, destinationKind: SendBalance, isMax: Boolean): FeeEstimate? {
            feeReads++
            lastFeeIsMax = isMax
            feeGate?.await()
            return fee
        }
        var maxReads = 0
        override suspend fun maxSendable(source: SendBalance, destinationKind: SendBalance): Dash? {
            maxReads++
            maxGates[source]?.await()
            return max[source]
        }
        override suspend fun send(
            source: SendBalance,
            destination: SendDestination,
            amount: Dash,
            isMax: Boolean,
            expectedWalletIdHex: String?,
            coreMaxFee: Dash?
        ): ExternalSendResult {
            sends += ExternalSendRequest(source, destination, amount, isMax, expectedWalletIdHex, coreMaxFee)
            return sendGate?.await() ?: sendResult
        }

        var platformResumes = 0
        override suspend fun resumePendingPlatformFunding(): Int {
            platformResumes++
            return 0
        }
    }

    /** The persisted in-flight flag; [failReads]/[failWrites] make the store throw. */
    private class FakeMarker : ExternalSendInFlightMarker {
        var value = false
        var failReads = false
        var failWrites = false
        val log = mutableListOf<String>()

        /** When set, [clear] suspends on it (after counting the call in [clearCalls]). */
        var clearGate: CompletableDeferred<Unit>? = null
        var clearCalls = 0

        override suspend fun isSet(): Boolean {
            if (failReads) throw java.io.IOException("datastore")
            return value
        }

        /** When set, [set] suspends on it before writing (a slow marker write). */
        var setGate: CompletableDeferred<Unit>? = null

        override suspend fun set() {
            setGate?.await()
            if (failWrites) throw java.io.IOException("datastore")
            log += "set"
            value = true
        }

        override suspend fun clear() {
            clearCalls++
            clearGate?.await()
            if (failWrites) throw java.io.IOException("datastore")
            log += "clear"
            value = false
        }
    }

    private companion object {
        const val WALLET_A = "wallet-a"
    }

    private val service = FakeService()
    private val marker = FakeMarker()
    private lateinit var executor: ExternalSendExecutor

    /** The Settings "Advanced mode" switch; most tests cover Advanced mode. */
    private val advancedMode = MutableStateFlow(true)

    /** What the view model reads the mode from: [advancedMode] unless a test holds the read. */
    private var advancedModeSource: Flow<Boolean> = advancedMode

    /** The selected currency; [MutableSharedFlow], so the same one can be emitted again. */
    private val currency = MutableSharedFlow<String>(replay = 1).apply { tryEmit("USD") }

    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        useSdkWithdrawalCoreFeeRate()
        executor = newExecutor()
    }

    private fun newExecutor() = ExternalSendExecutor(service, marker, CoroutineScope(UnconfinedTestDispatcher()))

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private var autoHideSource: Flow<Boolean?> = flowOf(false)

    @Test
    fun autoHideBalance_followsTheSetting_andMasksWhenItCannotBeRead() {
        autoHideSource = flowOf(true)
        assertEquals(true, buildViewModel().uiState.value.autoHideBalance)
        autoHideSource = flowOf(false)
        assertEquals(false, buildViewModel().uiState.value.autoHideBalance)
        // Never set: shown, as Home does.
        autoHideSource = flowOf(null)
        assertEquals(false, buildViewModel().uiState.value.autoHideBalance)
        autoHideSource = flow { throw java.io.IOException("datastore") }
        assertEquals(true, buildViewModel().uiState.value.autoHideBalance)
    }

    private fun buildViewModel(
        savedState: SavedStateHandle = SavedStateHandle(),
        rate: ExchangeRate? = null,
        isConnectLink: (String) -> Boolean = { false },
        contactPayees: ContactPayeeResolver = ContactPayeeResolver { PayeeLookup.NotContact(null) },
        rates: Flow<ExchangeRate?> = flowOf(rate),
        connectGate: Flow<Boolean> = kotlinx.coroutines.flow.emptyFlow()
    ): ExternalSendViewModel {
        val walletUIConfig = mockk<WalletUIConfig> {
            every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns currency
            every { observeAdvancedMode() } returns advancedModeSource
            every { observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE) } returns autoHideSource
        }
        val rates = mockk<ExchangeRatesProvider> {
            every { observeExchangeRate(any()) } returns rates
        }
        return ExternalSendViewModel(
            service, executor, walletUIConfig, rates, savedState, network,
            isConnectLink = isConnectLink, connectGate = connectGate, contactPayees = contactPayees
        )
    }

    private fun ExternalSendViewModel.goToAmount(address: String) {
        onAddressChanged(address)
        onAddressContinue()
    }

    private fun ExternalSendViewModel.type(amount: String) {
        amount.forEach { onKeyInput(it.toString()) }
    }

    // ── address step ─────────────────────────────────────────────────────────

    @Test
    fun address_states_gateContinue_andShowAnErrorOnlyForBadInput() {
        val viewModel = buildViewModel()
        with(viewModel.uiState.value) {
            assertEquals(DestinationParse.Empty, addressParse)
            assertFalse(addressError)
            assertFalse(canContinueAddress)
        }

        viewModel.onAddressChanged("not an address")
        assertTrue(viewModel.uiState.value.addressError)
        assertFalse(viewModel.uiState.value.canContinueAddress)

        viewModel.onAddressChanged(mainnetCoreAddress)
        assertEquals(DestinationParse.WrongNetwork, viewModel.uiState.value.addressParse)
        assertTrue(viewModel.uiState.value.addressError)
        assertFalse(viewModel.uiState.value.canContinueAddress)

        viewModel.onAddressContinue()
        assertEquals(ExternalSendStep.ADDRESS, viewModel.uiState.value.step)

        viewModel.onAddressChanged(coreAddress)
        assertFalse(viewModel.uiState.value.addressError)
        assertTrue(viewModel.uiState.value.canContinueAddress)
        viewModel.onAddressContinue()
        assertEquals(ExternalSendStep.AMOUNT, viewModel.uiState.value.step)
        assertEquals(SendDestination.Core(coreAddress), viewModel.uiState.value.destination)
    }

    @Test
    fun clipboard_offersOnlyDestinationsOfThisNetwork_andPastesTheTappedOne() {
        val viewModel = buildViewModel()
        viewModel.onClipboardRead("pay $shieldedAddress or $mainnetCoreAddress please")
        assertTrue(viewModel.uiState.value.clipboardShown)
        assertEquals(listOf(shieldedAddress), viewModel.uiState.value.clipboardEntries)

        viewModel.onClipboardEntrySelected(shieldedAddress)
        assertEquals(shieldedAddress, viewModel.uiState.value.addressInput)
        assertFalse(viewModel.uiState.value.clipboardShown)
        assertTrue(viewModel.uiState.value.canContinueAddress)
    }

    @Test
    fun clipboard_withNoAddress_showsNoEntries() {
        val viewModel = buildViewModel()
        viewModel.onClipboardRead(null)
        assertTrue(viewModel.uiState.value.clipboardShown)
        assertTrue(viewModel.uiState.value.clipboardEntries.isEmpty())
    }

    @Test
    fun clipboard_onlyTheFirstTokensAreValidated() {
        val viewModel = buildViewModel()
        val filler = List(ExternalSendViewModel.MAX_CLIPBOARD_TOKENS) { "word" }.joinToString(" ")
        viewModel.onClipboardRead("$filler $shieldedAddress")
        assertTrue(viewModel.uiState.value.clipboardEntries.isEmpty())

        viewModel.onClipboardRead("${filler.substringAfter(' ')} $shieldedAddress")
        assertEquals(listOf(shieldedAddress), viewModel.uiState.value.clipboardEntries)
    }

    @Test
    fun clipboard_textPastTheCharacterBound_isIgnored() {
        val viewModel = buildViewModel()
        val padding = " ".repeat(ExternalSendViewModel.MAX_CLIPBOARD_CHARS)
        viewModel.onClipboardRead("$padding$shieldedAddress")
        assertTrue(viewModel.uiState.value.clipboardEntries.isEmpty())
    }

    /** A token too long to be any destination does not hide a real address next to it. */
    @Test
    fun clipboard_withAnOversizedToken_stillOffersTheAddress() {
        val viewModel = buildViewModel()
        viewModel.onClipboardRead("${"2".repeat(4_000)} $shieldedAddress")
        assertEquals(listOf(shieldedAddress), viewModel.uiState.value.clipboardEntries)
    }

    // ── Basic mode (Advanced mode off) ───────────────────────────────────────

    @Test
    fun basicMode_refusesPlatformAndIdentityDestinations_andSaysWhy() {
        advancedMode.value = false
        val viewModel = buildViewModel()
        for (input in listOf(platformAddress, platformP2shAddress, identityId, "dash:$platformAddress?amount=1")) {
            viewModel.onAddressChanged(input)
            with(viewModel.uiState.value) {
                assertTrue(input, destinationNeedsAdvancedMode)
                assertTrue(input, addressError)
                assertFalse(input, canContinueAddress)
            }
            viewModel.onAddressContinue()
            assertEquals(input, ExternalSendStep.ADDRESS, viewModel.uiState.value.step)
        }
        // Core and Shielded are Basic-mode destinations.
        for (input in listOf(coreAddress, shieldedAddress)) {
            viewModel.onAddressChanged(input)
            with(viewModel.uiState.value) {
                assertFalse(input, destinationNeedsAdvancedMode)
                assertFalse(input, addressError)
                assertTrue(input, canContinueAddress)
            }
        }
        // An invalid input is invalid, not "needs Advanced mode".
        viewModel.onAddressChanged("garbage")
        assertTrue(viewModel.uiState.value.addressError)
        assertFalse(viewModel.uiState.value.destinationNeedsAdvancedMode)
    }

    @Test
    fun aTypedOrPastedPaymentLink_continuesToTheOlderSendScreen_inBothModes() {
        for (advanced in listOf(true, false)) {
            advancedMode.value = advanced
            val viewModel = buildViewModel()
            for (link in listOf(
                "dash:$coreAddress?amount=0.5&bt=001122334455",
                "dash:?r=https://example.com/invoice",
                "pay:?r=https://example.com/invoice"
            )) {
                viewModel.onAddressChanged(link)
                with(viewModel.uiState.value) {
                    assertTrue(link, addressIsPaymentRequest)
                    assertFalse(link, addressError)
                    // No message under the field: the screen must not call it invalid.
                    assertNull(link, addressErrorMessage(this))
                    assertTrue(link, canContinueAddress)
                }
                // Returned for the screen to open; this flow stays on the address page.
                assertEquals(link, link, viewModel.onAddressContinue())
                assertEquals(link, ExternalSendStep.ADDRESS, viewModel.uiState.value.step)
            }
            // A plain destination still continues here, and garbage is still invalid.
            viewModel.onAddressChanged(coreAddress)
            assertNull(viewModel.onAddressContinue())
            assertEquals(ExternalSendStep.AMOUNT, viewModel.uiState.value.step)
            viewModel.onBack()
            viewModel.onAddressChanged("garbage")
            assertTrue(viewModel.uiState.value.addressError)
            assertEquals(
                if (advanced) R.string.external_send_invalid_address else R.string.external_send_invalid_address_basic,
                addressErrorMessage(viewModel.uiState.value)
            )
            assertNull(viewModel.onAddressContinue())
        }
    }

    @Test
    fun theClipboardOffersPaymentLinks() {
        advancedMode.value = false
        val viewModel = buildViewModel()
        val invoice = "dash:?r=https://example.com/invoice"
        viewModel.onClipboardRead("$invoice $platformAddress")
        assertEquals(listOf(invoice), viewModel.uiState.value.clipboardEntries)
    }

    /** A link entered while DashConnect was off is classified again when it turns on, and off. */
    @Test
    fun aDashConnectLink_isClassifiedAgain_whenTheGateChanges() {
        val link = "dashpay://connect?x=1"
        val gate = MutableStateFlow(false)
        val viewModel = buildViewModel(isConnectLink = { gate.value && it == link }, connectGate = gate)
        viewModel.onAddressChanged(link)
        assertFalse(viewModel.uiState.value.addressIsConnectLink)
        assertFalse(viewModel.uiState.value.canContinueAddress)
        gate.value = true
        assertTrue(viewModel.uiState.value.addressIsConnectLink)
        assertTrue(viewModel.uiState.value.canContinueAddress)
        gate.value = false
        assertFalse(viewModel.uiState.value.addressIsConnectLink)
        assertFalse(viewModel.uiState.value.canContinueAddress)
    }

    @Test
    fun aPastedDashConnectLink_continues_whereDashConnectIsSupported() {
        val link = "dash-key:abc"
        val viewModel = buildViewModel(isConnectLink = { it == link })
        viewModel.onAddressChanged(" $link ")
        with(viewModel.uiState.value) {
            assertTrue(addressIsConnectLink)
            assertFalse(addressError)
            assertNull(addressErrorMessage(this))
            // The fragment opens Connections; the flow itself stays on the address page.
            assertTrue(canContinueAddress)
        }
        assertNull(viewModel.onAddressContinue())
        assertEquals(ExternalSendStep.ADDRESS, viewModel.uiState.value.step)

        // Without DashConnect the same text is just invalid input.
        val unsupported = buildViewModel()
        unsupported.onAddressChanged(link)
        with(unsupported.uiState.value) {
            assertFalse(addressIsConnectLink)
            assertTrue(addressError)
            assertFalse(canContinueAddress)
        }
    }

    @Test
    fun aLabelledCoreLink_isPaidHere_withItsAmount_inBothModes() {
        // The older Send screen never kept a label as the memo, so the link stays here.
        for (advanced in listOf(true, false)) {
            advancedMode.value = advanced
            val viewModel = buildViewModel()
            val link = "dash:$coreAddress?amount=0.5&label=Coffee"
            viewModel.onAddressChanged(link)
            with(viewModel.uiState.value) {
                assertFalse(link, addressIsPaymentRequest)
                assertFalse(link, addressError)
                assertTrue(link, canContinueAddress)
            }
            assertNull(viewModel.onAddressContinue())
            with(viewModel.uiState.value) {
                assertEquals(ExternalSendStep.AMOUNT, step)
                assertEquals(SendDestination.Core(coreAddress), destination)
                assertEquals(Dash(50_000_000L), amount)
            }
        }
    }

    @Test
    fun basicMode_listsCoreAndShieldedSourcesOnly() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        advancedMode.value = false
        service.hasIdentity.value = true
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        assertEquals(listOf(SendBalance.CORE, SendBalance.SHIELDED), viewModel.uiState.value.sources)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)

        // A Shielded destination opens on the Shielded balance, as in Advanced mode.
        viewModel.onBack()
        viewModel.goToAmount(shieldedAddress)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
    }

    @Test
    fun basicMode_aPrefilledPlatformAddress_staysOnTheAddressPage() {
        // The Home scan of a Platform address in Basic mode.
        advancedMode.value = false
        val viewModel = buildViewModel(SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to platformAddress)))
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.ADDRESS, step)
            assertNull(destination)
            assertTrue(destinationNeedsAdvancedMode)
        }
        assertTrue(service.sends.isEmpty())
    }

    @Test
    fun basicMode_clipboardOffersCoreAndShieldedAddressesOnly() {
        advancedMode.value = false
        val viewModel = buildViewModel()
        viewModel.onClipboardRead("$platformAddress $identityId $coreAddress $shieldedAddress")
        assertEquals(listOf(coreAddress, shieldedAddress), viewModel.uiState.value.clipboardEntries)
    }

    @Test
    fun basicMode_doesNotRestoreAPlatformDestinationOrSource() {
        advancedMode.value = false
        val platformSaved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to platformAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name
            )
        )
        with(buildViewModel(platformSaved).uiState.value) {
            assertEquals(ExternalSendStep.ADDRESS, step)
            assertNull(destination)
        }

        val coreSaved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to coreAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name,
                ExternalSendViewModel.KEY_SOURCE to SendBalance.PLATFORM.name,
                ExternalSendViewModel.KEY_SOURCE_CHOSEN to true
            )
        )
        with(buildViewModel(coreSaved).uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendBalance.CORE, source)
            assertFalse(sourceChosenByUser)
        }
    }

    @Test
    fun aRestoredIdentityPick_isKeptWhileTheIdentityIsUnknown_andDroppedOnlyWhenAbsent() {
        // The mode is read before the identity: the restore runs with hasIdentity still unknown.
        service.hasIdentity.value = null
        val saved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to coreAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name,
                ExternalSendViewModel.KEY_SOURCE to SendBalance.IDENTITY.name,
                ExternalSendViewModel.KEY_SOURCE_CHOSEN to true
            )
        )
        val viewModel = buildViewModel(saved)
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.IDENTITY, source)
            assertTrue(sourceChosenByUser)
            // Not listed while unknown: nothing can be sent from it yet.
            assertFalse(canContinueAmount)
        }

        service.hasIdentity.value = true
        assertEquals(SendBalance.IDENTITY, viewModel.uiState.value.source)
        assertTrue(viewModel.uiState.value.sourceChosenByUser)

        // A confirmed absence drops it for the destination's own kind.
        service.hasIdentity.value = false
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        assertFalse(viewModel.uiState.value.sourceChosenByUser)
    }

    @Test
    fun aRestoredIdentityPick_isNotRestored_whenTheIdentityIsAlreadyKnownAbsent() {
        // The identity read (no identity) lands before the mode read.
        val mode = MutableSharedFlow<Boolean>()
        advancedModeSource = mode
        service.hasIdentity.value = false
        val saved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to coreAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name,
                ExternalSendViewModel.KEY_SOURCE to SendBalance.IDENTITY.name,
                ExternalSendViewModel.KEY_SOURCE_CHOSEN to true
            )
        )
        val viewModel = buildViewModel(saved)
        assertEquals(false, viewModel.uiState.value.hasIdentity)

        runBlocking { mode.emit(true) }
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendBalance.CORE, source)
            assertFalse(sourceChosenByUser)
        }
    }

    @Test
    fun aRestoredMax_ofASourceThatIsNotRestored_becomesTheNewSourcesMax() {
        // Saved in Advanced mode: Platform paying a Core address, at Platform's 1 DASH Max.
        advancedMode.value = false
        val coreMax = Dash(3_064_752)
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = coreMax
        val saved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to coreAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name,
                ExternalSendViewModel.KEY_SOURCE to SendBalance.PLATFORM.name,
                ExternalSendViewModel.KEY_SOURCE_CHOSEN to true,
                ExternalSendViewModel.KEY_AMOUNT to "1",
                ExternalSendViewModel.KEY_MAX_DUFFS to oneDash.duffs
            )
        )
        with(buildViewModel(saved).uiState.value) {
            assertEquals(SendBalance.CORE, source)
            assertFalse(maxPending)
            assertTrue(isMax)
            // Core's own Max, never Platform's 1 DASH.
            assertEquals(coreMax, amount)
        }
    }

    @Test
    fun aRestoredMax_ofTheRestoredSource_staysExact() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = Dash(1_500_000)
        val saved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to coreAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name,
                ExternalSendViewModel.KEY_SOURCE to SendBalance.SHIELDED.name,
                ExternalSendViewModel.KEY_SOURCE_CHOSEN to true,
                ExternalSendViewModel.KEY_MAX_DUFFS to oneDash.duffs
            )
        )
        with(buildViewModel(saved).uiState.value) {
            assertEquals(SendBalance.SHIELDED, source)
            assertEquals(oneDash, maxAmount)
            assertFalse(maxPending)
        }
    }

    @Test
    fun sendsAtOrAboveTheBiometricLimit_needThePin() {
        assertFalse(externalSendRequiresPin(Dash(49_999_999), 0.5f))
        assertTrue(externalSendRequiresPin(Dash(50_000_000), 0.5f))
        assertTrue(externalSendRequiresPin(twoDash, 0.5f))
        assertFalse(externalSendRequiresPin(twoDash, 5f))
        // A limit that does not parse fails closed.
        assertTrue(externalSendRequiresPin(Dash(1), Float.NaN))
        assertTrue(externalSendRequiresPin(Dash(1), Float.POSITIVE_INFINITY))
    }

    @Test
    fun anEditBeforeTheModeIsRead_isIgnored_soThePrefillIsNotMixedWithIt() {
        val mode = MutableSharedFlow<Boolean>()
        advancedModeSource = mode
        val viewModel = buildViewModel(SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to coreAddress)))
        // The screen disables the address page meanwhile; any input that still arrives is ignored.
        assertFalse(viewModel.uiState.value.acceptsInput)
        viewModel.onAddressChanged(shieldedAddress)
        viewModel.onClipboardRead(shieldedAddress)
        viewModel.onClipboardEntrySelected(shieldedAddress)
        assertEquals("", viewModel.uiState.value.addressInput)
        assertFalse(viewModel.uiState.value.clipboardShown)

        runBlocking { mode.emit(true) }
        with(viewModel.uiState.value) {
            assertTrue(acceptsInput)
            assertEquals(coreAddress, addressInput)
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendDestination.Core(coreAddress), destination)
        }
        // Once read, edits apply.
        viewModel.onBack()
        viewModel.onAddressChanged(shieldedAddress)
        assertEquals(shieldedAddress, viewModel.uiState.value.addressInput)
    }

    @Test
    fun theFlowWaitsForTheModeBeforeUsingThePrefill() {
        val mode = MutableSharedFlow<Boolean>()
        advancedModeSource = mode
        val viewModel = buildViewModel(SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to platformAddress)))
        with(viewModel.uiState.value) {
            assertNull(advancedMode)
            assertEquals(ExternalSendStep.ADDRESS, step)
            assertFalse(canContinueAddress)
        }

        runBlocking { mode.emit(true) }
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendDestination.Platform(platformAddress), destination)
        }
    }

    @Test
    fun turningAdvancedModeOff_onAPlatformAmountPage_returnsToTheAddressPage() {
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        assertEquals(ExternalSendStep.AMOUNT, viewModel.uiState.value.step)

        advancedMode.value = false
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.ADDRESS, step)
            assertTrue(destinationNeedsAdvancedMode)
            assertFalse(canContinueAmount)
        }
    }

    @Test
    fun basicMode_aClipboardOfOnlyPlatformAndIdentityDestinations_saysAdvancedModeIsNeeded() {
        advancedMode.value = false
        val viewModel = buildViewModel()
        viewModel.onClipboardRead("$platformAddress $identityId")
        with(viewModel.uiState.value) {
            assertTrue(clipboardShown)
            assertTrue(clipboardEntries.isEmpty())
            assertTrue(clipboardNeedsAdvancedMode)
        }
        // A destination Basic mode sends to is offered instead: no message.
        viewModel.onClipboardRead("$platformAddress $coreAddress")
        assertEquals(listOf(coreAddress), viewModel.uiState.value.clipboardEntries)
        assertFalse(viewModel.uiState.value.clipboardNeedsAdvancedMode)
        // Nothing of this network: only "no address".
        viewModel.onClipboardRead("hello $mainnetCoreAddress")
        assertFalse(viewModel.uiState.value.clipboardNeedsAdvancedMode)

        // Turning Advanced mode on offers them.
        viewModel.onClipboardRead("$platformAddress $identityId")
        advancedMode.value = true
        assertEquals(listOf(platformAddress, identityId), viewModel.uiState.value.clipboardEntries)
        assertFalse(viewModel.uiState.value.clipboardNeedsAdvancedMode)
    }

    @Test
    fun turningAdvancedModeOff_dropsPlatformAndIdentityClipboardSuggestions() {
        val viewModel = buildViewModel()
        viewModel.onClipboardRead("$platformAddress $identityId $shieldedAddress")
        assertEquals(listOf(platformAddress, identityId, shieldedAddress), viewModel.uiState.value.clipboardEntries)

        advancedMode.value = false
        assertEquals(listOf(shieldedAddress), viewModel.uiState.value.clipboardEntries)
        assertFalse(viewModel.uiState.value.clipboardNeedsAdvancedMode)
    }

    @Test
    fun aModeSwitchDuringASend_isAppliedOnceTheFormIsEditableAgain() {
        val gate = CompletableDeferred<ExternalSendResult>()
        service.sendGate = gate
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)
        viewModel.type("1")
        viewModel.onAmountContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))

        // Switched off mid-send: what the send shows is kept.
        advancedMode.value = false
        assertEquals(ExternalSendStep.AMOUNT, viewModel.uiState.value.step)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)

        // Not sent, acknowledged: back to editing under Basic mode's rules.
        gate.complete(ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED))
        viewModel.onResultAcknowledged()
        with(viewModel.uiState.value) {
            assertTrue(formEditable)
            assertEquals(ExternalSendStep.ADDRESS, step)
            assertTrue(destinationNeedsAdvancedMode)
        }
    }

    @Test
    fun turningAdvancedModeOff_dropsAPlatformSourceForACoreDestination() {
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)

        advancedMode.value = false
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendBalance.CORE, source)
            assertFalse(sourceChosenByUser)
        }
    }

    // ── source choice ────────────────────────────────────────────────────────

    @Test
    fun initialSource_isTheDestinationsOwnKind() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        val core = buildViewModel().apply { goToAmount(coreAddress) }
        assertEquals(SendBalance.CORE, core.uiState.value.source)

        val shielded = buildViewModel().apply { goToAmount(shieldedAddress) }
        assertEquals(SendBalance.SHIELDED, shielded.uiState.value.source)

        // Platform pays both kinds of Platform address (Core pays only P2PKH ones).
        val platform = buildViewModel().apply { goToAmount(platformAddress) }
        assertEquals(SendBalance.PLATFORM, platform.uiState.value.source)
        val p2sh = buildViewModel().apply { goToAmount(platformP2shAddress) }
        assertEquals(SendBalance.PLATFORM, p2sh.uiState.value.source)

        // A URI's destination counts the same.
        val uri = buildViewModel().apply { goToAmount("dash:$shieldedAddress?amount=0.5") }
        assertEquals(SendBalance.SHIELDED, uri.uiState.value.source)
    }

    @Test
    fun initialSource_isCore_whileTheDestinationsKindIsUnfundedOrUnknown_thenFollowsItsBalance() {
        val viewModel = buildViewModel()
        // The Shielded balance is not read yet: Core, which pays a Shielded address.
        viewModel.goToAmount(shieldedAddress)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        // Read as empty: still Core.
        service.balances.getValue(SendBalance.SHIELDED).value = Dash.ZERO
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        // Funded: the destination's own kind.
        service.balances.getValue(SendBalance.SHIELDED).value = oneDash
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        assertEquals(oneDash, viewModel.uiState.value.balance)
        // An unknown read on the way does not flip it back.
        service.balances.getValue(SendBalance.SHIELDED).value = null
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
    }

    @Test
    fun initialSource_staysOnASourceThatPays_whenTheOwnKindCannotCoverTheAmount() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.type("1")
        // 0.1 Shielded cannot pay 1 DASH: Core, which can, stays.
        service.balances.getValue(SendBalance.SHIELDED).value = Dash(10_000_000)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        // Enough to cover it: the own kind.
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
    }

    @Test
    fun aSelectedPlatformBalance_thatOnlyEqualsTheAmount_isInsufficient() {
        service.balances.getValue(SendBalance.PLATFORM).value = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        viewModel.type("1")
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.PLATFORM, source)
            assertEquals(Dash(oneDash.duffs - 100_000), limit)
            assertEquals(AmountEntryProblem.InsufficientFunds, amountProblem)
            assertFalse(canContinueAmount)
        }
    }

    @Test
    fun initialSource_leavesAPlatformBalance_thatCannotAlsoPayTheFeeReserve() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.PLATFORM).value = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        // No amount yet: Platform can send something.
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)
        viewModel.type("1")
        // One duff short of the amount and the reserve (100 000 duffs): Core, which pays it.
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(oneDash.duffs + 99_999)
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.CORE, source)
            assertNull(amountProblem)
            assertTrue(canContinueAmount)
        }
        // Exactly the amount: the same.
        service.balances.getValue(SendBalance.PLATFORM).value = oneDash
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        // The amount and the reserve: the own kind, and it can continue.
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(oneDash.duffs + 100_000)
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.PLATFORM, source)
            assertNull(amountProblem)
            assertTrue(canContinueAmount)
        }
    }

    @Test
    fun initialSource_leavesAnIdentityBalance_thatCannotAlsoPayTheFeeReserve() {
        service.hasIdentity.value = true
        service.ownIdentity = false
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(identityId)
        viewModel.type("1")
        // Core cannot pay another's identity: Shielded, the first that can.
        service.balances.getValue(SendBalance.IDENTITY).value = oneDash
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.SHIELDED, source)
            assertTrue(canContinueAmount)
        }
        service.balances.getValue(SendBalance.IDENTITY).value = Dash(oneDash.duffs + 100_000)
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.IDENTITY, source)
            assertTrue(canContinueAmount)
        }
    }

    @Test
    fun initialSource_withNoAmount_isNotAPlatformBalanceWithinTheFeeReserve() {
        // At the reserve nothing can be sent from it, as from an empty balance.
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(100_000)
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(100_001)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)
        // A pick of the user's stays whatever it holds.
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(100_000)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)
    }

    @Test
    fun initialSource_neverChangesUnderAnOpenConfirmSheet() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val confirm = requireNotNull(viewModel.uiState.value.confirm)
        assertEquals(SendBalance.CORE, confirm.request.source)
        // A Shielded read that would now be the default does not move the open sheet's source.
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        assertEquals(confirm.request, viewModel.confirmedRequest())
    }

    @Test
    fun max_keepsItsSource_throughALateReadAndARestore() {
        service.balances.getValue(SendBalance.SHIELDED).value = oneDash
        service.max[SendBalance.SHIELDED] = oneDash
        val saved = SavedStateHandle()
        val first = buildViewModel(saved)
        first.goToAmount(shieldedAddress)
        // The automatic pick: the funded own kind.
        assertEquals(SendBalance.SHIELDED, first.uiState.value.source)
        first.onMaxClick()
        assertTrue(first.uiState.value.sourceChosenByUser)

        // Process recreation, with the Shielded balance not read yet.
        service.balances.getValue(SendBalance.SHIELDED).value = null
        val restored = buildViewModel(saved)
        with(restored.uiState.value) {
            assertEquals(SendBalance.SHIELDED, source)
            assertTrue(isMax)
            assertEquals(oneDash, amount)
        }
    }

    @Test
    fun initialSource_keepsTheUsersPick_whenTheDestinationsKindIsFunded() {
        val viewModel = buildViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.onSourceSelected(SendBalance.CORE)
        service.balances.getValue(SendBalance.SHIELDED).value = oneDash
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        assertTrue(viewModel.uiState.value.sourceChosenByUser)
    }

    @Test
    fun initialSource_isTheFirstSupported_whenTheDestinationsKindIsNotListed() {
        // No identity: the Identity balance is not listed, and Core tops up only our own
        // identity, so an identity destination opens on the first supported: Shielded.
        service.hasIdentity.value = false
        service.ownIdentity = false
        val viewModel = buildViewModel().apply { goToAmount(identityId) }
        assertFalse(SendBalance.IDENTITY in viewModel.uiState.value.sources)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
    }

    @Test
    fun initialSource_followsTheDestinationsKind_untilTheUserPicks() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)

        // A new destination re-picks for its kind.
        viewModel.onBack()
        viewModel.goToAmount(shieldedAddress)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)

        // A pick of the user's stays for the same destination ...
        viewModel.onSourceSelected(SendBalance.CORE)
        viewModel.onBack()
        viewModel.goToAmount(shieldedAddress)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)

        // ... and a new destination re-picks again.
        viewModel.onBack()
        viewModel.goToAmount(coreAddress)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        viewModel.onBack()
        viewModel.goToAmount(platformAddress)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)
    }

    @Test
    fun initialSource_forAnIdentity_isTheIdentity_orCoreWhenItIsOurOwn() {
        service.balances.getValue(SendBalance.IDENTITY).value = twoDash
        service.hasIdentity.value = true
        service.ownIdentity = false
        val other = buildViewModel().apply { goToAmount(identityId) }
        assertEquals(SendBalance.IDENTITY, other.uiState.value.source)
        // Core tops up only a managed identity; Platform tops up anyone's (platform#5860).
        assertEquals(SendSupport.NEEDS_OWN_IDENTITY, other.uiState.value.supportOf(SendBalance.CORE))
        assertEquals(SendSupport.SUPPORTED, other.uiState.value.supportOf(SendBalance.PLATFORM))
        other.onSourceSelected(SendBalance.CORE)
        assertEquals(SendBalance.IDENTITY, other.uiState.value.source)
        other.onSourceSelected(SendBalance.PLATFORM)
        assertEquals(SendBalance.PLATFORM, other.uiState.value.source)

        // Our own identity: the Identity balance cannot pay itself, so the first supported, Core.
        service.ownIdentity = true
        val own = buildViewModel().apply { goToAmount(identityId) }
        assertEquals(SendBalance.CORE, own.uiState.value.source)
        assertEquals(SendSupport.SUPPORTED, own.uiState.value.supportOf(SendBalance.PLATFORM))

        // Could not tell: Core fails closed; Platform does not depend on it (the send
        // refuses when the managed set is unreadable).
        service.ownIdentity = null
        val unknown = buildViewModel().apply { goToAmount(identityId) }
        assertEquals(SendSupport.NEEDS_OWN_IDENTITY, unknown.uiState.value.supportOf(SendBalance.CORE))
        assertEquals(SendSupport.SUPPORTED, unknown.uiState.value.supportOf(SendBalance.PLATFORM))
    }

    @Test
    fun sourceSelection_ignoresUnsupportedAndUnlistedSources() {
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformP2shAddress)

        // Core cannot pay a P2SH Platform address.
        viewModel.onSourceSelected(SendBalance.CORE)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)

        // No identity: the Identity row is not listed and cannot be picked.
        assertFalse(SendBalance.IDENTITY in viewModel.uiState.value.sources)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)

        viewModel.onSourceSelected(SendBalance.SHIELDED)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        assertTrue(viewModel.uiState.value.sourceChosenByUser)

        service.hasIdentity.value = true
        assertTrue(SendBalance.IDENTITY in viewModel.uiState.value.sources)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.IDENTITY, viewModel.uiState.value.source)
    }

    @Test
    fun switchingSource_dropsTheOldBalanceAndMax() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformP2shAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        assertEquals(twoDash, viewModel.uiState.value.balance)
        assertEquals(oneDash, viewModel.uiState.value.maxSendable)

        viewModel.onSourceSelected(SendBalance.PLATFORM)
        assertNull(viewModel.uiState.value.balance)
        assertNull(viewModel.uiState.value.maxSendable)
    }

    // ── Quick send (lock screen, kept unlocked) ─────────────────────────────

    private fun quickSendViewModel(rates: Flow<ExchangeRate?> = flowOf(null)) =
        buildViewModel(SavedStateHandle(mapOf(ExternalSendViewModel.ARG_QUICK_SEND to true)), rates = rates)

    @Test
    fun quickSend_followsBasicMode_whateverTheSetting() {
        advancedMode.value = true
        service.hasIdentity.value = true
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(coreAddress)

        assertEquals(false, viewModel.uiState.value.advancedMode)
        assertEquals(listOf(SendBalance.CORE, SendBalance.SHIELDED), viewModel.uiState.value.sources)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
    }

    @Test
    fun quickSend_hidesTheBalance_maxAndInsufficientFunds_untilTheUserAuthenticates() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = Dash(199_990_000)
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(coreAddress)
        assertTrue(viewModel.uiState.value.balanceHidden)

        // Max says the balance: ignored until the fragment has authenticated.
        viewModel.onMaxClick()
        assertFalse(viewModel.uiState.value.isMax)

        // More than the balance: neither said nor blocked; the funds are checked after the PIN.
        viewModel.onKeyInput("5")
        assertEquals(AmountEntryProblem.InsufficientFunds, viewModel.uiState.value.amountProblem)
        assertNull(viewModel.uiState.value.shownAmountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)

        viewModel.onBalanceRevealed()
        assertFalse(viewModel.uiState.value.balanceHidden)
        assertEquals(AmountEntryProblem.InsufficientFunds, viewModel.uiState.value.shownAmountProblem)
        viewModel.onMaxClick()
        assertTrue(viewModel.uiState.value.isMax)
        assertEquals(Dash(199_990_000), viewModel.uiState.value.amount)
    }

    @Test
    fun quickSend_theSourceDoesNotFollowTheFunds_untilTheUserAuthenticates() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.type("1")
        // The destination's own kind, whether or not the Shielded balance read now covers 1 DASH
        // (outside the quick send, 0.1 Shielded leaves Core selected).
        service.balances.getValue(SendBalance.SHIELDED).value = Dash(10_000_000)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        service.balances.getValue(SendBalance.SHIELDED).value = Dash(10_000_000)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        assertTrue(viewModel.uiState.value.canContinueAmount)

        // Authenticated: the usual rule, Core, which pays 1 DASH.
        viewModel.onBalanceRevealed()
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
    }

    @Test
    fun quickSend_maxAfterThePin_keepsTheSourceOnShow_andAppliesItsMax() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = Dash(199_000_000)
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(shieldedAddress)
        // The gross Shielded balance: more than Shielded can send after its fee.
        viewModel.type("2")
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)

        // Max asked the PIN (ExternalSendFragment.withAuthentication): Shielded, the source on
        // show, stays rather than giving way to Core, and its Max applies.
        viewModel.onBalanceRevealed(keepSource = true)
        viewModel.onMaxClick()
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.SHIELDED, source)
            assertTrue(isMax)
            assertEquals(Dash(199_000_000), amount)
            assertTrue(sourceChosenByUser)
        }
    }

    @Test
    fun quickSend_checksTheFundsAfterTheConfirmsAuthentication() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("5")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())

        // The fragment's authentication reveals the balances; 5 DASH is more than they hold.
        viewModel.onBalanceRevealed()
        assertFalse(viewModel.coversConfirmedAmount(request))
        assertNull(viewModel.uiState.value.confirm)
        assertEquals(AmountEntryProblem.InsufficientFunds, viewModel.uiState.value.shownAmountProblem)
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun quickSend_offersMax_whateverTheFunds_untilTheUserAuthenticates() {
        // Core holds too little for a Max: none is read.
        service.balances.getValue(SendBalance.CORE).value = Dash(1_000)
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(coreAddress)
        assertNull(viewModel.uiState.value.maxSendable)
        assertTrue(viewModel.uiState.value.offersMax)

        // Authenticated: Max did nothing, and is no longer offered.
        viewModel.onBalanceRevealed(keepSource = true)
        viewModel.onMaxClick()
        assertFalse(viewModel.uiState.value.isMax)
        assertFalse(viewModel.uiState.value.offersMax)
    }

    @Test
    fun quickSend_maxKeepsTheSourceItWasTappedOn() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.SHIELDED).value = Dash(10_000_000)
        service.max[SendBalance.SHIELDED] = Dash(9_000_000)
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.type("1")
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)

        // Max on Shielded: revealing the balances for it does not pick Core, which pays 1 DASH.
        viewModel.onBalanceRevealed(keepSource = true)
        viewModel.onMaxClick()
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        assertTrue(viewModel.uiState.value.isMax)
        assertEquals(Dash(9_000_000), viewModel.uiState.value.amount)
    }

    @Test
    fun quickSend_checksTheConfirmedAmount_notOneTheRateMovedDuringThePin() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        val rates = MutableStateFlow<ExchangeRate?>(usd100)
        val viewModel = quickSendViewModel(rates)
        viewModel.goToAmount(coreAddress)
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("150")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertEquals(Dash(150_000_000), request.amount)

        // The rate halves during the PIN: the page's $150 is now 3 DASH; the confirmed 1.5 still fits.
        rates.value = ExchangeRate("USD", "50")
        viewModel.onBalanceRevealed()
        assertTrue(viewModel.coversConfirmedAmount(request))
        assertEquals(request, viewModel.uiState.value.confirm?.request)
    }

    @Test
    fun quickSend_aCoveredAmount_goesOnToTheSend() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        val viewModel = quickSendViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())

        viewModel.onBalanceRevealed()
        assertTrue(viewModel.coversConfirmedAmount(request))
        assertEquals(request, viewModel.uiState.value.confirm?.request)
    }

    @Test
    fun quickSend_aProcessRestore_bringsBackNoAmount() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = Dash(199_990_000)
        val saved = SavedStateHandle(
            mapOf(
                ExternalSendViewModel.ARG_QUICK_SEND to true,
                ExternalSendViewModel.KEY_SEEDED to true,
                ExternalSendViewModel.KEY_ADDRESS to coreAddress,
                ExternalSendViewModel.KEY_STEP to ExternalSendStep.AMOUNT.name,
                ExternalSendViewModel.KEY_SOURCE to SendBalance.CORE.name,
                ExternalSendViewModel.KEY_SOURCE_CHOSEN to true,
                ExternalSendViewModel.KEY_AMOUNT to "1.9999",
                ExternalSendViewModel.KEY_MAX_DUFFS to 199_990_000L,
                ExternalSendViewModel.KEY_MAX_PENDING to true
            )
        )
        with(buildViewModel(saved).uiState.value) {
            assertTrue(balanceHidden)
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertFalse(isMax)
            assertFalse(maxPending)
            assertEquals(Dash.ZERO, amount)
        }
    }

    @Test
    fun outsideTheQuickSend_theBalanceShows_andTheSettingDecidesTheMode() {
        advancedMode.value = true
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)

        assertFalse(viewModel.uiState.value.balanceHidden)
        assertEquals(true, viewModel.uiState.value.advancedMode)
        viewModel.onKeyInput("5")
        assertEquals(AmountEntryProblem.InsufficientFunds, viewModel.uiState.value.shownAmountProblem)
    }

    // ── Max ──────────────────────────────────────────────────────────────────

    @Test
    fun max_isUnavailableWhileUnknown_andSetsTheExactMaxWhenKnown() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        assertNull(viewModel.uiState.value.maxSendable)
        viewModel.onMaxClick()
        assertFalse(viewModel.uiState.value.isMax)
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)

        service.max[SendBalance.CORE] = Dash(199_990_000)
        service.balances.getValue(SendBalance.CORE).value = Dash(200_000_001)
        viewModel.onMaxClick()
        assertTrue(viewModel.uiState.value.isMax)
        assertEquals(Dash(199_990_000), viewModel.uiState.value.amount)

        viewModel.onKeyInput("back")
        assertFalse(viewModel.uiState.value.isMax)
    }

    // ── Continue gating ──────────────────────────────────────────────────────

    @Test
    fun continue_needsAKnownBalance_andAnAmountWithinIt() {
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        assertFalse("unknown balance", viewModel.uiState.value.canContinueAmount)

        service.balances.getValue(SendBalance.CORE).value = twoDash
        assertTrue(viewModel.uiState.value.canContinueAmount)

        viewModel.type("0")
        assertEquals(Dash.COIN * 10L, viewModel.uiState.value.amount)
        assertFalse("over the balance", viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun continue_isBoundedByTheMaxSendable_whenKnown() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformP2shAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.type("1.5")
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun coreToCore_typedAmount_mustLeaveTheLeastFeeOfAPayment() {
        // The fee of a typed Core payment is paid on top: an amount the pooled balance covers
        // but not with that fee is refused here, not by the SDK after the confirm sheet.
        service.balances.getValue(SendBalance.CORE).value = oneDash
        service.max[SendBalance.CORE] = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        assertEquals(Dash(oneDash.duffs - CORE_PAYMENT_LEAST_FEE_DUFFS), viewModel.uiState.value.limit)
        assertTrue(viewModel.uiState.value.exceedsBalance)
        assertFalse(viewModel.uiState.value.canContinueAmount)

        viewModel.onKeyInput("back")
        viewModel.type("0.99")
        assertTrue(viewModel.uiState.value.canContinueAmount)

        // A Max takes its fee out of the amount, so it may be the whole pooled balance.
        viewModel.onMaxClick()
        assertTrue(viewModel.uiState.value.isMax)
        assertEquals(oneDash, viewModel.uiState.value.amount)
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun platformToCore_isBoundedByItsMaxOnly_neverByTheBalance() {
        // MO-1121 QA: 0.02039398 on Platform; the fee reserve and the 27 360-duff Core fee leave 0.01611538.
        val cap = Dash(1_611_538L)
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(2_039_398L)
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)

        // Max unknown (unreadable or none): Continue is blocked, not bounded by the balance.
        assertNull(viewModel.uiState.value.maxSendable)
        viewModel.type("0.01")
        assertNull(viewModel.uiState.value.limit)
        assertFalse("unknown max", viewModel.uiState.value.canContinueAmount)

        // Known: the cap bounds the amount, and Max fills exactly the cap.
        service.max[SendBalance.PLATFORM] = cap
        service.balances.getValue(SendBalance.PLATFORM).value = Dash(2_039_399L)
        assertEquals(cap, viewModel.uiState.value.limit)
        assertTrue(viewModel.uiState.value.canContinueAmount)
        viewModel.onMaxClick()
        assertTrue(viewModel.uiState.value.isMax)
        assertEquals(cap, viewModel.uiState.value.amount)
        assertTrue(viewModel.uiState.value.canContinueAmount)

        // The QA amount: under the balance, over the cap.
        val over = ExternalSendUIState(
            advancedMode = true,
            step = ExternalSendStep.AMOUNT,
            destination = SendDestination.Core(coreAddress),
            source = SendBalance.PLATFORM,
            amountText = "0.01739398",
            balance = Dash(2_039_398L),
            maxSendable = cap
        )
        assertTrue(over.exceedsBalance)
        assertFalse(over.canContinueAmount)
        assertTrue(over.copy(amountText = "0.01611538").canContinueAmount)
        assertFalse(over.copy(amountText = "0.01611539").canContinueAmount)
        // Other pairs keep the balance as the bound while their Max is unknown.
        assertTrue(over.copy(source = SendBalance.SHIELDED, maxSendable = null).canContinueAmount)
    }

    @Test
    fun continue_isBlockedForAnUnsupportedPair() {
        val state = ExternalSendUIState(
            advancedMode = true,
            step = ExternalSendStep.AMOUNT,
            destination = SendDestination.Platform(platformP2shAddress),
            source = SendBalance.CORE,
            amountText = "1",
            balance = twoDash
        )
        assertFalse(state.canContinueAmount)
        // A P2PKH Platform address is payable from Core.
        assertTrue(state.copy(destination = SendDestination.Platform(platformAddress)).canContinueAmount)
        assertTrue(state.copy(source = SendBalance.SHIELDED).canContinueAmount)
    }

    @Test
    fun continue_isAllowedForThePairsTheInt37SdkAdded() {
        val state = ExternalSendUIState(
            advancedMode = true,
            step = ExternalSendStep.AMOUNT,
            destination = SendDestination.Core(coreAddress),
            source = SendBalance.PLATFORM,
            amountText = "1",
            balance = twoDash,
            maxSendable = twoDash,
            hasIdentity = true
        )
        // Platform → Core (partial withdrawal, bounded by its known Max), Platform / Identity →
        // Shielded (third-party shields).
        assertTrue(state.canContinueAmount)
        assertFalse(state.copy(maxSendable = null).canContinueAmount)
        assertTrue(state.copy(destination = SendDestination.Shielded(shieldedAddress)).canContinueAmount)
        assertTrue(
            state.copy(source = SendBalance.IDENTITY, destination = SendDestination.Shielded(shieldedAddress))
                .canContinueAmount
        )
    }

    @Test
    fun continue_toAnIdentity_needsItToBeFound_andUnknownCanBeRetried() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.resolution = IdentityResolution.NotFound
        val viewModel = buildViewModel()
        viewModel.goToAmount(identityId)
        viewModel.type("1")
        assertEquals(IdentityResolution.NotFound, viewModel.uiState.value.identityResolution)
        assertFalse(viewModel.uiState.value.canContinueAmount)

        service.resolution = IdentityResolution.Unknown
        viewModel.onRetryIdentity()
        assertEquals(IdentityResolution.Unknown, viewModel.uiState.value.identityResolution)
        assertFalse(viewModel.uiState.value.canContinueAmount)

        service.resolution = IdentityResolution.Found(null)
        viewModel.onRetryIdentity()
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    // ── confirm and send ─────────────────────────────────────────────────────

    @Test
    fun confirm_carriesTheExactRequest_andTheFee() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        service.fee = FeeEstimate(Dash(1_000), exact = false)
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onMaxClick()
        viewModel.onAmountContinue()

        val confirm = requireNotNull(viewModel.uiState.value.confirm)
        // A Core → Core Max carries the fee the sheet took out of it: the recipient is paid
        // exactly amount − fee.
        assertEquals(
            ExternalSendRequest(
                SendBalance.CORE,
                SendDestination.Core(coreAddress),
                twoDash,
                isMax = true,
                WALLET_A,
                coreMaxFee = Dash(1_000)
            ),
            confirm.request
        )
        assertEquals(service.fee, confirm.fee)
        assertFalse(confirm.feeLoading)
        // The Max's own fee figure was asked for (every payable coin, uncapped).
        assertEquals(true, service.lastFeeIsMax)
        // A Core Max: the fee comes out of the amount.
        assertTrue(confirm.feeIncluded)
        assertEquals(twoDash - Dash(1_000), confirm.recipientAmount)
        assertEquals(twoDash, confirm.total)
        assertEquals(confirm.request, viewModel.confirmedRequest())
    }

    @Test
    fun aCoreMax_sendsTheFeeTheSheetShowed_andAConfirmBeforeItArrived_isRefused() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        service.fee = FeeEstimate(Dash(1_000), exact = false)
        val feeGate = CompletableDeferred<Unit>()
        service.feeGate = feeGate
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onMaxClick()
        viewModel.onAmountContinue()

        // While the fee (and so the recipient amount) is loading, Confirm captures nothing; a
        // request taken from the sheet then is refused once the fee has arrived.
        assertFalse(requireNotNull(viewModel.uiState.value.confirm).canConfirm)
        assertNull(viewModel.confirmedRequest())
        val early = requireNotNull(viewModel.uiState.value.confirm).request
        assertNull(early.coreMaxFee)
        feeGate.complete(Unit)
        assertFalse(viewModel.submit(early))
        assertTrue(service.sends.isEmpty())

        val confirmed = requireNotNull(viewModel.confirmedRequest())
        assertEquals(Dash(1_000), confirmed.coreMaxFee)
        assertTrue(viewModel.submit(confirmed))
        assertEquals(Dash(1_000), service.sends.single().coreMaxFee)
    }

    @Test
    fun aNonMaxOrNonCoreSend_carriesNoCoreMaxFee() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.fee = FeeEstimate(Dash(1_000), exact = false)
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        assertNull(requireNotNull(viewModel.confirmedRequest()).coreMaxFee)
        assertEquals(false, service.lastFeeIsMax)
    }

    @Test
    fun aCoreMax_withTheFeeUnknown_hasNoRecipientAmount() {
        val coreMax = ExternalSendConfirm(
            ExternalSendRequest(SendBalance.CORE, SendDestination.Core(coreAddress), twoDash, isMax = true, WALLET_A),
            fee = null,
            feeLoading = true
        )
        assertTrue(coreMax.feeIncluded)
        // Not the gross amount: that would overstate what the recipient receives.
        assertNull(coreMax.recipientAmount)
        assertNull(coreMax.copy(feeLoading = false).recipientAmount)
        // The total of a Core Max is the confirmed amount itself, fee or not.
        assertEquals(twoDash, coreMax.total)
        assertEquals(twoDash - Dash(1_000), coreMax.copy(fee = FeeEstimate(Dash(1_000), exact = true), feeLoading = false).recipientAmount)
    }

    @Test
    fun platformToCore_aFailedMaxRead_isRetried_whileTheBalanceIsUnchanged() {
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.PLATFORM] = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        viewModel.type("1")
        assertNull(viewModel.uiState.value.maxSendable)
        // Max is the bound for Platform → Core: unknown blocks Continue.
        assertFalse(viewModel.uiState.value.canContinueAmount)

        // The balance does not change (the feed is distinct); only the retry can recover.
        service.max[SendBalance.PLATFORM] = oneDash
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()

        assertEquals(oneDash, viewModel.uiState.value.maxSendable)
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun coreToCore_aFailedMaxRead_isRetried_whileTheBalanceIsUnchanged() {
        // The payable-coin count behind the Max reserve could not be read: Max is unknown.
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        assertNull(viewModel.uiState.value.maxSendable)

        // The count recovers with the balance unchanged (the feed is distinct): the retry
        // brings Max back.
        service.max[SendBalance.CORE] = twoDash
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()

        assertEquals(twoDash, viewModel.uiState.value.maxSendable)
        viewModel.onMaxClick()
        assertTrue(viewModel.uiState.value.isMax)
    }

    @Test
    fun aCoreMax_withItsFeeUnreadable_cannotBeConfirmed_andTheFeeIsReRead() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        // The payable-coin count became unreadable after Max was offered: no Max fee.
        service.fee = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onMaxClick()
        viewModel.onAmountContinue()

        val unknown = requireNotNull(viewModel.uiState.value.confirm)
        assertFalse(unknown.feeLoading)
        assertNull(unknown.recipientAmount)
        // Confirm is disabled and captures nothing, so the user never authenticates for a send
        // the service would refuse.
        assertFalse(unknown.canConfirm)
        assertNull(viewModel.confirmedRequest())

        // The count recovers while the sheet is open: the fee is re-read on the poll cadence.
        service.fee = FeeEstimate(Dash(1_000), exact = false)
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()

        val known = requireNotNull(viewModel.uiState.value.confirm)
        assertTrue(known.canConfirm)
        assertEquals(twoDash - Dash(1_000), known.recipientAmount)
        val confirmed = requireNotNull(viewModel.confirmedRequest())
        assertEquals(Dash(1_000), confirmed.coreMaxFee)
        assertTrue(viewModel.submit(confirmed))
        assertEquals(Dash(1_000), service.sends.single().coreMaxFee)
    }

    @Test
    fun aCoreMax_whoseFeeIsBrieflyTooHigh_isReRead_untilItCanBeConfirmed() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = twoDash
        // Outputs not yet attributed to an account inflate the payable-coin count: the fee read
        // leaves the recipient nothing.
        service.fee = FeeEstimate(twoDash, exact = false)
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onMaxClick()
        viewModel.onAmountContinue()
        assertFalse(requireNotNull(viewModel.uiState.value.confirm).canConfirm)
        assertNull(viewModel.confirmedRequest())

        // The attribution catches up with the balance unchanged: the re-read fee is usable.
        service.fee = FeeEstimate(Dash(1_000), exact = false)
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()

        assertTrue(requireNotNull(viewModel.uiState.value.confirm).canConfirm)
        assertEquals(Dash(1_000), requireNotNull(viewModel.confirmedRequest()).coreMaxFee)
    }

    @Test
    fun aCoreMax_leavingTheRecipientLessThanTheDustLimit_cannotBeConfirmed() {
        val request = ExternalSendRequest(SendBalance.CORE, SendDestination.Core(coreAddress), twoDash, isMax = true, WALLET_A)
        fun sheet(fee: Long) = ExternalSendConfirm(
            request.copy(coreMaxFee = Dash(fee)),
            fee = FeeEstimate(Dash(fee), exact = false),
            feeLoading = false
        )
        assertFalse(sheet(twoDash.duffs - CORE_PAYMENT_DUST_LIMIT_DUFFS + 1).canConfirm)
        assertTrue(sheet(twoDash.duffs - CORE_PAYMENT_DUST_LIMIT_DUFFS).canConfirm)
        // Not a Core → Core Max: the fee is informational, and an unknown one never blocks.
        assertTrue(ExternalSendConfirm(request.copy(isMax = false), fee = null, feeLoading = false).canConfirm)
    }

    @Test
    fun coreToCore_aBalanceNoMaxCanExistFor_isNotPolled() {
        // An empty or CoinJoin-only wallet: the pooled balance cannot cover one coin's fee and
        // the dust limit, so its unknown Max is not re-read on the poll cadence.
        val smallest = Dash(sendAllFeeReserveDuffs(1) + CORE_PAYMENT_DUST_LIMIT_DUFFS)
        assertFalse(coreToCoreMaxCanExist(Dash.ZERO))
        assertFalse(coreToCoreMaxCanExist(smallest - Dash(1)))
        assertTrue(coreToCoreMaxCanExist(smallest))
        service.balances.getValue(SendBalance.CORE).value = Dash.ZERO
        service.max[SendBalance.CORE] = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        mainDispatcher.scheduler.runCurrent()
        val before = service.maxReads
        mainDispatcher.scheduler.advanceTimeBy(3 * ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()
        assertEquals(before, service.maxReads)

        // A new balance a Max could exist for is read at once, and an unknown Max for it is
        // re-read on the poll cadence.
        service.balances.getValue(SendBalance.CORE).value = smallest
        mainDispatcher.scheduler.runCurrent()
        val afterBalance = service.maxReads
        assertTrue(afterBalance > before)
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()
        assertTrue(service.maxReads > afterBalance)
    }

    @Test
    fun anUnknownFee_hasNoTotal() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.fee = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val confirm = requireNotNull(viewModel.uiState.value.confirm)
        assertNull(confirm.fee)
        assertFalse(confirm.feeLoading)
        assertNull(confirm.total)

        // Platform → Platform too: its fee is paid on top, so no Total without it.
        val platform = buildViewModel()
        platform.goToAmount(platformAddress)
        platform.onSourceSelected(SendBalance.PLATFORM)
        platform.type("1")
        platform.onAmountContinue()
        val platformConfirm = requireNotNull(platform.uiState.value.confirm)
        assertNull(platformConfirm.fee)
        assertFalse(platformConfirm.feeLoading)
        assertNull(platformConfirm.total)
    }

    @Test
    fun submit_sendsTheCapturedRequest_andRefusesAnyOther() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val captured = requireNotNull(viewModel.confirmedRequest())

        assertFalse(viewModel.submit(captured.copy(amount = twoDash)))
        assertTrue(service.sends.isEmpty())

        assertTrue(viewModel.submit(captured))
        assertEquals(listOf(captured), service.sends)
        assertNull(viewModel.uiState.value.confirm)
    }

    /**
     * thepastaclaw (#1724): the money-path readiness rule is re-checked after authentication. A
     * shielded spend that begins reconciling while the PIN is up makes the shielded balance
     * unknown (null); the captured request is then not sent and the sheet closes back to the
     * amount step. Once the balance is known again, re-opening the sheet sends once.
     */
    @Test
    fun submit_isRefusedWhileTheSourceBalanceBecameUnknown_andSendsOnceItIsKnownAgain() {
        val shielded = service.balances.getValue(SendBalance.SHIELDED)
        shielded.value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val captured = requireNotNull(viewModel.confirmedRequest())

        shielded.value = null
        assertFalse(viewModel.submit(captured))
        assertTrue(service.sends.isEmpty())
        assertNull("the refused sheet closes", viewModel.uiState.value.confirm)
        assertFalse(viewModel.uiState.value.canContinueAmount)
        assertFalse("no sheet: a stale captured request is refused", viewModel.submit(captured))
        assertTrue(service.sends.isEmpty())

        shielded.value = twoDash
        viewModel.onAmountContinue()
        val reopened = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(reopened))
        assertEquals(listOf(reopened), service.sends)
        assertNull(viewModel.uiState.value.confirm)
    }

    /** The Confirm tap path: the balance became unknown before Confirm, so no PIN prompt; the sheet closes. */
    @Test
    fun confirmTap_whileTheSourceBalanceIsUnknown_closesTheSheet_andReturnsNoRequest() {
        val shielded = service.balances.getValue(SendBalance.SHIELDED)
        shielded.value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.type("1")
        viewModel.onAmountContinue()
        assertTrue(viewModel.uiState.value.confirm != null)

        shielded.value = null
        assertNull(viewModel.confirmedRequest())
        assertNull("the refused sheet closes", viewModel.uiState.value.confirm)
        assertTrue(service.sends.isEmpty())

        shielded.value = twoDash
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        assertEquals(listOf(request), service.sends)
    }

    @Test
    fun aRunningSend_showsSending_andTheResultWhenItLands_evenOnALaterVisit() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        val gate = CompletableDeferred<ExternalSendResult>()
        service.sendGate = gate
        val viewModel = buildViewModel()
        viewModel.goToAmount(shieldedAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.type("1")
        viewModel.onAmountContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(ExternalSendStatus.Sending(shieldedLeg = true), viewModel.uiState.value.status)
        assertFalse(viewModel.uiState.value.canContinueAmount)
        // Leaving while sending is allowed; it does not cancel the send.
        assertFalse(viewModel.onBack())

        // A later visit (new ViewModel) picks the same send up.
        val later = buildViewModel()
        assertEquals(ExternalSendStatus.Sending(shieldedLeg = true), later.uiState.value.status)
        gate.complete(ExternalSendResult.Sent("txid"))
        assertEquals(ExternalSendStatus.Done(ExternalSendResult.Sent("txid")), later.uiState.value.status)
    }

    @Test
    fun eachResult_mapsToItsOwnOutcome() {
        val results = listOf(
            ExternalSendResult.Sent(null),
            ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS),
            ExternalSendResult.MayHaveGoneThrough,
            ExternalSendResult.InterruptedCompletesAutomatically
        )
        results.forEach { result ->
            service.sendResult = result
            service.balances.getValue(SendBalance.CORE).value = twoDash
            val viewModel = buildViewModel()
            viewModel.goToAmount(coreAddress)
            viewModel.type("1")
            viewModel.onAmountContinue()
            assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
            assertEquals(ExternalSendStatus.Done(result), viewModel.uiState.value.status)
            viewModel.onResultAcknowledged()
            assertEquals(ExternalSendStatus.Idle, viewModel.uiState.value.status)
        }

        assertEquals(R.string.external_send_sent_title, resultContentFor(results[0]).title)
        assertEquals(R.string.external_send_not_sent_insufficient_funds, resultContentFor(results[1]).message)
        assertEquals(R.string.external_send_interrupted_message, resultContentFor(results[3]).message)
        // MO-1269: the internal transfer's pending shield names the balance it completes into.
        assertEquals(
            R.string.internal_transfer_completes_automatically_message,
            resultContentFor(ExternalSendResult.CompletesAutomatically).message
        )
        assertEquals(
            R.string.internal_transfer_completes_automatically_identity_shielded_message,
            resultContentFor(ExternalSendResult.CompletesAutomaticallyToIdentityShielded).message
        )
    }

    @Test
    fun mayHaveGoneThrough_isTerminal_withNoRetry() {
        service.sendResult = ExternalSendResult.MayHaveGoneThrough
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))

        val content = resultContentFor(ExternalSendResult.MayHaveGoneThrough)
        assertEquals(R.string.external_send_ambiguous_message, content.message)
        assertEquals(R.string.external_send_close, content.button)
        assertNotEquals(R.string.button_retry, content.button)
        // Unacknowledged: nothing can be confirmed or sent again.
        assertFalse(viewModel.uiState.value.canContinueAmount)
        assertNull(viewModel.confirmedRequest())
        assertFalse(executor.submit(request))
        assertEquals(1, service.sends.size)
    }

    @Test
    fun notSent_returnsToEditing() {
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED)
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        viewModel.submit(requireNotNull(viewModel.confirmedRequest()))
        assertEquals(R.string.external_send_edit, resultContentFor(ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED)).button)

        viewModel.onResultAcknowledged()
        assertEquals(ExternalSendStep.AMOUNT, viewModel.uiState.value.step)
        assertFalse(viewModel.uiState.value.finished)
        assertTrue(viewModel.uiState.value.formEditable)
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun anAcknowledgedOutcome_endsTheFlow_andTheFormStaysInert_onceTheExecutorIsIdle() {
        for (result in listOf(
            ExternalSendResult.Sent("txid"),
            ExternalSendResult.MayHaveGoneThrough,
            ExternalSendResult.InterruptedCompletesAutomatically
        )) {
            executor = newExecutor()
            service.sendResult = result
            service.max[SendBalance.CORE] = oneDash
            val saved = SavedStateHandle()
            val clearGate = CompletableDeferred<Unit>()
            marker.clearGate = clearGate
            val viewModel = sendOnce(buildViewModel(saved))
            assertEquals(ExternalSendStatus.Done(result), viewModel.uiState.value.status)

            viewModel.onResultAcknowledged()
            // Acknowledging (the marker still clearing): inert.
            assertTrue(viewModel.uiState.value.finished)
            assertFalse(viewModel.uiState.value.canContinueAmount)

            clearGate.complete(Unit)
            marker.clearGate = null
            assertEquals(ExternalSendExecution.Idle, executor.state.value)
            with(viewModel.uiState.value) {
                assertEquals(ExternalSendStatus.Idle, status)
                assertFalse(formEditable)
                assertFalse(canContinueAmount)
                assertFalse(canContinueAddress)
            }
            // Nothing in the form reacts, and back leaves instead of reopening the address page.
            val amountText = viewModel.uiState.value.amountText
            viewModel.onKeyInput("5")
            viewModel.onMaxClick()
            viewModel.onShowSourceSheet()
            viewModel.onAmountContinue()
            with(viewModel.uiState.value) {
                assertEquals(amountText, this.amountText)
                assertFalse(isMax)
                assertFalse(showSourceSheet)
                assertNull(confirm)
            }
            assertNull(viewModel.confirmedRequest())
            assertFalse(viewModel.onBack())

            // A process restore after acknowledging cannot re-enable the form.
            val restored = buildViewModel(saved)
            assertTrue(restored.uiState.value.finished)
            assertFalse(restored.uiState.value.canContinueAmount)
            service.sends.clear()
            marker.value = false
        }
    }

    // ── prefill and restore ──────────────────────────────────────────────────

    @Test
    fun aScannedDashUri_opensTheAmountStep_withItsAmount() {
        val viewModel = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to "dash:$coreAddress?amount=0.5"))
        )
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendDestination.Core(coreAddress), destination)
            assertEquals(Dash(50_000_000), amount)
        }
    }

    private val contactUserData = UsernameSearchResult(
        "alice",
        DashPayProfile("contactId", "alice", displayName = "Alice A."),
        null,
        null
    )
    private val contactAddress = ContactPaymentAddress(
        ContactPaymentTarget("ourId", "contactId", 1),
        Address.fromKey(TestNet3Params.get(), ECKey()),
        ContactAddressSource.SDK
    )

    @Test
    fun aContactLink_paysTheContactAddress_fromCore_andNamesTheContact() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        val asked = mutableListOf<String>()
        val viewModel = buildViewModel(
            contactPayees = { username ->
                asked += username
                PayeeLookup.Contact(contactUserData, contactAddress)
            }
        )
        viewModel.goToAmount("dash:$coreAddress?user=alice")
        assertEquals(listOf("alice"), asked)
        with(viewModel.uiState.value) {
            assertEquals("alice", payeeUsername)
            assertEquals("alice", payeeName)
            // Core only: the contact address is claimed around a Core send.
            assertEquals(listOf(SendBalance.CORE), sources)
            assertEquals(SendBalance.CORE, source)
            assertEquals(contactUserData, payeeUserData)
        }
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)

        viewModel.type("1")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.uiState.value.confirm).request
        // The contact's address, never the link's.
        assertEquals(SendDestination.Core(contactAddress.address.toBase58()), request.destination)
        assertEquals(contactAddress, request.contactPayment)
        assertEquals(SendBalance.CORE, request.source)
    }

    @Test
    fun aContactPayment_isSentInsideTheAddressGuard_whichGivesTheAddressBackOnlyWhenNothingWentOut() {
        val events = mutableListOf<String>()
        var guardFails: Exception? = null
        val guard = ContactPaymentSendGuard { _, send ->
            guardFails?.let { throw it }
            events += "claim"
            var broadcast = "none"
            val signals = ContactSendSignals { broadcast = it ?: "unknown" }
            try {
                send(signals).also { events += "used:$broadcast" }
            } catch (e: Exception) {
                events += if (signals.provenNotBroadcast) "given back" else "used"
                throw e
            }
        }
        val contactExecutor = ExternalSendExecutor(service, marker, CoroutineScope(UnconfinedTestDispatcher()), guard)
        val request = ExternalSendRequest(
            SendBalance.CORE,
            SendDestination.Core(contactAddress.address.toBase58()),
            oneDash,
            isMax = false,
            WALLET_A,
            contactPayment = contactAddress
        )
        fun sendOnce(): ExternalSendResult {
            assertTrue(contactExecutor.submit(request))
            val result = (contactExecutor.state.value as ExternalSendExecution.Finished).result
            contactExecutor.acknowledge()
            return result
        }

        service.sendResult = ExternalSendResult.Sent("tx1")
        assertEquals(ExternalSendResult.Sent("tx1"), sendOnce())
        assertEquals(listOf("claim", "used:tx1"), events)

        events.clear()
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS)
        assertEquals(ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS), sendOnce())
        assertEquals(listOf("claim", "given back"), events)

        events.clear()
        service.sendResult = ExternalSendResult.MayHaveGoneThrough
        assertEquals(ExternalSendResult.MayHaveGoneThrough, sendOnce())
        assertEquals(listOf("claim", "used:unknown"), events)

        // An address already paid (or being paid): nothing is sent, and the screen resolves the next.
        val sendsBefore = service.sends.size
        guardFails = ContactAddressAlreadyPaidException(contactAddress)
        assertEquals(ExternalSendResult.NotSent(NotSentReason.CONTACT_ADDRESS_USED), sendOnce())
        guardFails = ContactPaymentNotRecordableException(contactAddress)
        assertEquals(ExternalSendResult.NotSent(NotSentReason.GENERIC), sendOnce())
        assertEquals(sendsBefore, service.sends.size)

        // A payment that is not to a contact never goes through the guard.
        events.clear()
        guardFails = null
        service.sendResult = ExternalSendResult.Sent("tx2")
        assertTrue(contactExecutor.submit(request.copy(destination = SendDestination.Core(coreAddress), contactPayment = null)))
        assertTrue(events.isEmpty())
    }

    @Test
    fun aNonContactLink_paysTheLinksAddress_andKeepsTheProfileForAfterwards() {
        val viewModel = buildViewModel(contactPayees = { PayeeLookup.NotContact(contactUserData) })
        viewModel.goToAmount("dash:$coreAddress?user=alice")
        with(viewModel.uiState.value) {
            assertNull(payeeName)
            assertEquals(contactUserData, payeeUserData)
            assertFalse(payeeBlocks)
        }
        service.balances.getValue(SendBalance.CORE).value = twoDash
        viewModel.type("1")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.uiState.value.confirm).request
        assertEquals(SendDestination.Core(coreAddress), request.destination)
        assertNull(request.contactPayment)
    }

    @Test
    fun aPayeeLookup_blocksConfirm_untilItAnswers_andAnUnreadableOneOffersARetry() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val answers = ArrayDeque(listOf(CompletableDeferred<PayeeLookup>(), CompletableDeferred()))
        val viewModel = buildViewModel(contactPayees = { answers.first().await().also { answers.removeFirst() } })
        viewModel.goToAmount("dash:$coreAddress?user=alice")
        viewModel.type("1")
        with(viewModel.uiState.value) {
            assertNull(payee)
            assertTrue(payeeBlocks)
            assertFalse(canContinueAmount)
        }
        answers.first().complete(PayeeLookup.Unavailable)
        with(viewModel.uiState.value) {
            assertEquals(PayeeLookup.Unavailable, payee)
            assertTrue(payeeBlocks)
            assertFalse(canContinueAmount)
        }
        viewModel.onRetryPayee()
        assertNull(viewModel.uiState.value.payee)
        answers.first().complete(PayeeLookup.NotContact(null))
        with(viewModel.uiState.value) {
            assertFalse(payeeBlocks)
            assertTrue(canContinueAmount)
        }
    }

    private fun contactResolver(byId: suspend (String) -> PayeeLookup) = object : ContactPayeeResolver {
        override suspend fun lookup(username: String): PayeeLookup = PayeeLookup.NotContact(null)
        override suspend fun lookupUserId(userId: String, username: String?): PayeeLookup = byId(userId)
    }

    @Test
    fun aChosenContact_withoutACachedProfile_isPaid_andNamedByTheUsernamePassed() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val asked = mutableListOf<Pair<String, String?>>()
        val resolver = object : ContactPayeeResolver {
            override suspend fun lookup(username: String): PayeeLookup = PayeeLookup.NotContact(null)
            override suspend fun lookupUserId(userId: String, username: String?): PayeeLookup {
                asked += userId to username
                // The stand-in ContactPayeeLookup builds from the requests held (localContactOf).
                val standIn = UsernameSearchResult(
                    username.orEmpty(),
                    DashPayProfile(userId, username.orEmpty()),
                    null,
                    contactUserData.fromContactRequest
                )
                return PayeeLookup.Contact(standIn, contactAddress)
            }
        }
        val named = buildViewModel(
            SavedStateHandle(
                mapOf(
                    ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId",
                    ExternalSendViewModel.ARG_CONTACT_USERNAME to "bob"
                )
            ),
            contactPayees = resolver
        )
        assertEquals(listOf("contactId" to "bob"), asked)
        with(named.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertFalse(payeeBlocks)
            assertEquals("bob", payeeName)
            assertEquals("bob", payeeUserData?.dashPayProfile?.username)
        }
        // No name given (an older caller): still paid, shown by the address, no profile offered.
        val nameless = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId")),
            contactPayees = resolver
        )
        assertEquals("contactId" to null, asked.last())
        with(nameless.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertFalse(payeeBlocks)
            assertNull(payeeName)
            assertNull(payeeUserData)
        }
    }

    @Test
    fun aChosenContact_opensOnTheAmount_atTheirContactAddress_fromCore() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val gate = CompletableDeferred<PayeeLookup>()
        val viewModel = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId")),
            contactPayees = contactResolver { gate.await() }
        )
        with(viewModel.uiState.value) {
            assertEquals("contactId", contactUserId)
            assertEquals(ExternalSendStep.ADDRESS, step)
            assertTrue(payeeBlocks)
        }
        gate.complete(PayeeLookup.Contact(contactUserData, contactAddress))
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendDestination.Core(contactAddress.address.toBase58()), destination)
            assertEquals("alice", payeeName)
            assertEquals(listOf(SendBalance.CORE), sources)
            assertFalse(payeeBlocks)
        }
        viewModel.type("1")
        viewModel.onAmountContinue()
        assertEquals(contactAddress, requireNotNull(viewModel.uiState.value.confirm).request.contactPayment)
        // Opened on the amount: Back leaves, to the profile it came from.
        viewModel.onDismissConfirm()
        assertFalse(viewModel.onBack())
    }

    @Test
    fun aChosenContact_thatCannotBeResolved_staysBlocked_andOffersARetry() {
        val answers = ArrayDeque<PayeeLookup>(listOf(PayeeLookup.Unavailable, PayeeLookup.NotContact(null)))
        val viewModel = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId")),
            contactPayees = contactResolver { answers.removeFirst() }
        )
        assertEquals(PayeeLookup.Unavailable, viewModel.uiState.value.payee)
        assertEquals(ExternalSendStep.ADDRESS, viewModel.uiState.value.step)
        viewModel.onRetryPayee()
        // No longer a contact: nothing to pay, still on the lookup page.
        assertEquals(PayeeLookup.NotContact(null), viewModel.uiState.value.payee)
        assertEquals(ExternalSendStep.ADDRESS, viewModel.uiState.value.step)
        assertTrue(viewModel.uiState.value.payeeBlocks)
    }

    @Test
    fun aRefusedContactAddress_isLookedUpAgain_onTheAmountPage_withARetry_andTheAmountKept() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val next = ContactPaymentAddress(
            ContactPaymentTarget("ourId", "contactId", 1),
            Address.fromKey(TestNet3Params.get(), ECKey()),
            ContactAddressSource.SDK
        )
        val answers = ArrayDeque<PayeeLookup>(
            listOf(PayeeLookup.Contact(contactUserData, contactAddress), PayeeLookup.Unavailable, PayeeLookup.Contact(contactUserData, next))
        )
        val viewModel = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId")),
            contactPayees = contactResolver { answers.removeFirst() }
        )
        viewModel.type("1")
        viewModel.onAmountContinue()
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.CONTACT_ADDRESS_USED)
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        viewModel.onResultAcknowledged()
        // The next address could not be read: still on the amount page, which says so and
        // offers a retry (the screen's status covers a chosen contact there too).
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals("contactId", contactUserId)
            assertEquals(PayeeLookup.Unavailable, payee)
            assertTrue(payeeBlocks)
            assertFalse(canContinueAmount)
        }
        viewModel.onRetryPayee()
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendDestination.Core(next.address.toBase58()), destination)
            assertEquals(oneDash, amount)
            assertTrue(canContinueAmount)
        }
    }

    @Test
    fun aRestoredChosenContact_keepsAnExactMax() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = oneDash
        val saved = SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId"))
        val resolver = contactResolver { PayeeLookup.Contact(contactUserData, contactAddress) }
        val first = buildViewModel(saved, contactPayees = resolver)
        first.onMaxClick()
        assertTrue(first.uiState.value.isMax)

        // Process recreation: Max comes back exact, on the same (Core) source.
        val restored = buildViewModel(saved, contactPayees = resolver)
        with(restored.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendBalance.CORE, source)
            assertTrue(isMax)
            assertEquals(oneDash, amount)
        }
    }

    @Test
    fun aRestoredChosenContact_whoseLookupFailsFirst_keepsAnExactMax_throughTheRetry() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.max[SendBalance.CORE] = oneDash
        val saved = SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId"))
        val contact = PayeeLookup.Contact(contactUserData, contactAddress)
        val first = buildViewModel(saved, contactPayees = contactResolver { contact })
        first.onMaxClick()
        assertTrue(first.uiState.value.isMax)

        // Process recreation whose first lookup cannot be read; the user retries.
        var answer: PayeeLookup = PayeeLookup.Unavailable
        val restored = buildViewModel(saved, contactPayees = contactResolver { answer })
        assertEquals(PayeeLookup.Unavailable, restored.uiState.value.payee)
        answer = contact
        restored.onRetryPayee()
        with(restored.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertTrue(isMax)
            assertEquals(oneDash, amount)
        }
    }

    @Test
    fun aRestoredChosenContact_keepsAnExactAmountShownInFiat_alsoThroughARetry() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val saved = SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId"))
        val contact = PayeeLookup.Contact(contactUserData, contactAddress)
        val exact = Dash(12_345_678)
        val first = buildViewModel(saved, contactPayees = contactResolver { contact }, rate = usd100)
        first.type("0.12345678")
        first.onCurrencySelected(dashMode = false)
        assertEquals(exact, first.uiState.value.amount)

        // Process recreation: never the amount the rounded fiat text would give.
        val restored = buildViewModel(saved, contactPayees = contactResolver { contact }, rate = usd100)
        with(restored.uiState.value) {
            assertFalse(dashMode)
            assertEquals("12.35", amountText)
            assertEquals(exact, amount)
        }

        // Again, with a first lookup that cannot be read; the user retries.
        var answer: PayeeLookup = PayeeLookup.Unavailable
        val retried = buildViewModel(saved, contactPayees = contactResolver { answer }, rate = usd100)
        assertEquals(PayeeLookup.Unavailable, retried.uiState.value.payee)
        answer = contact
        retried.onRetryPayee()
        with(retried.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertFalse(dashMode)
            assertEquals("12.35", amountText)
            assertEquals(exact, amount)
        }
    }

    @Test
    fun aRestoredChosenContact_showsItsExactAmountAtTheRateNow_knownBeforeOrAfterTheContact() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val contact = PayeeLookup.Contact(contactUserData, contactAddress)
        val exact = Dash(12_345_678)
        val usd50 = ExchangeRate("USD", "50")
        for (rateFirst in listOf(true, false)) {
            val saved = SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "contactId"))
            val first = buildViewModel(saved, contactPayees = contactResolver { contact }, rate = usd100)
            first.type("0.12345678")
            first.onCurrencySelected(dashMode = false)
            assertEquals("12.35", first.uiState.value.amountText)

            // Process recreation; the rate halved meanwhile.
            val lookup = CompletableDeferred<PayeeLookup>()
            val rates = MutableStateFlow(if (rateFirst) usd50 else null)
            val restored = buildViewModel(saved, contactPayees = contactResolver { lookup.await() }, rates = rates)
            lookup.complete(contact)
            rates.value = usd50
            with(restored.uiState.value) {
                assertEquals(ExternalSendStep.AMOUNT, step)
                assertFalse(dashMode)
                assertEquals("rateFirst=$rateFirst", "6.17", amountText)
                assertEquals(exact, amount)
            }
        }
    }

    @Test
    fun theReceipt_offersTheProfileOfThePaymentItShows_notTheOpenForms() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val gate = CompletableDeferred<ExternalSendResult>()
        service.sendGate = gate
        // A link naming alice, sent; the user leaves while it runs.
        val first = buildViewModel(contactPayees = { PayeeLookup.NotContact(contactUserData) })
        first.goToAmount("dash:$coreAddress?user=alice")
        first.type("1")
        first.onAmountContinue()
        assertTrue(first.submit(requireNotNull(first.confirmedRequest())))

        // Another user's Pay screen opens meanwhile.
        val bob = UsernameSearchResult("bob", DashPayProfile("bobId", "bob"), null, null)
        val second = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_CONTACT_USER_ID to "bobId")),
            contactPayees = contactResolver { PayeeLookup.Contact(bob, contactAddress) }
        )
        assertEquals(bob, second.uiState.value.payeeUserData)
        gate.complete(ExternalSendResult.Sent(lockTxId))
        assertEquals(lockTxId, second.openTransactionResult.value)
        // The receipt is alice's payment: her profile, never bob's.
        assertEquals(contactUserData, second.uiState.value.resultPayee)
    }

    @Test
    fun linksWithoutACoreUsername_lookNothingUp() {
        val asked = mutableListOf<String>()
        val viewModel = buildViewModel(contactPayees = { asked += it; PayeeLookup.Unavailable })
        for (input in listOf(coreAddress, "dash:$coreAddress?amount=1", "dash:$shieldedAddress?user=alice")) {
            viewModel.goToAmount(input)
            assertNull(input, viewModel.uiState.value.payeeUsername)
            assertFalse(input, viewModel.uiState.value.payeeBlocks)
            viewModel.onBack()
        }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun back_fromAPrefilledAmountStep_leavesTheFlow_butReturnsToATypedAddress() {
        // Opened on a scanned destination (Send tab or Home): Back leaves, to that screen.
        val saved = SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to "dash:$coreAddress?amount=0.5"))
        val scanned = buildViewModel(saved)
        assertEquals(ExternalSendStep.AMOUNT, scanned.uiState.value.step)
        assertFalse(scanned.onBack())
        assertEquals(ExternalSendStep.AMOUNT, scanned.uiState.value.step)
        // Still so after a process restore.
        assertFalse(buildViewModel(saved).onBack())

        // A prefilled `user=` link opens on the amount step too.
        val link = "dash:$coreAddress?user=alice"
        val named = buildViewModel(SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to link)))
        assertEquals(ExternalSendStep.AMOUNT, named.uiState.value.step)
        assertFalse(named.onBack())

        // Typed, pasted or chosen from the clipboard on the address page: Back returns to it.
        val typed = buildViewModel()
        typed.goToAmount(coreAddress)
        assertTrue(typed.onBack())
        assertEquals(ExternalSendStep.ADDRESS, typed.uiState.value.step)
        // From the address page, Back leaves.
        assertFalse(typed.onBack())
    }

    @Test
    fun savedState_restoresAddressAmountAndSource() {
        val saved = SavedStateHandle()
        val first = buildViewModel(saved)
        first.goToAmount(platformAddress)
        first.onSourceSelected(SendBalance.PLATFORM)
        first.type("1.25")

        val restored = buildViewModel(saved)
        with(restored.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(platformAddress, addressInput)
            assertEquals(SendDestination.Platform(platformAddress), destination)
            assertEquals("1.25", amountText)
            assertEquals(SendBalance.PLATFORM, source)
            assertTrue(sourceChosenByUser)
        }
    }

    @Test
    fun savedState_restoresAMaxAmountOnAUserChosenSource() {
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.PLATFORM] = oneDash
        val saved = SavedStateHandle()
        val first = buildViewModel(saved)
        first.goToAmount(platformAddress)
        first.onSourceSelected(SendBalance.PLATFORM)
        first.onMaxClick()

        val restored = buildViewModel(saved)
        assertEquals(SendBalance.PLATFORM, restored.uiState.value.source)
        assertTrue(restored.uiState.value.isMax)
        assertEquals(oneDash, restored.uiState.value.amount)
    }

    @Test
    fun back_closesSheets_thenReturnsToTheAddress_thenLeaves() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onShowSourceSheet()
        assertTrue(viewModel.onBack())
        assertFalse(viewModel.uiState.value.showSourceSheet)
        assertTrue(viewModel.onBack())
        assertEquals(ExternalSendStep.ADDRESS, viewModel.uiState.value.step)
        assertFalse(viewModel.onBack())
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    @Test
    fun shorten_keepsTheFirst7AndLast8() {
        assertEquals("tdash1z...lrs27eg4", ExternalSendViewModel.shorten("tdash1zqumn3c48sdenak7qr0f8jplrs27eg4"))
        assertEquals("short", ExternalSendViewModel.shorten("short"))
    }

    @Test
    fun scanAction_routesEachKindOfCode() {
        val connect = { input: String -> input.startsWith("dash-key:") }
        assertEquals(
            AdvancedScanAction.DashConnect("dash-key:abc"),
            AdvancedSendViewModel.scanActionFor("dash-key:abc", network, supportsConnect = true, isDashConnect = connect, advancedMode = true)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = false),
            AdvancedSendViewModel.scanActionFor("dash-key:abc", network, supportsConnect = false, isDashConnect = connect, advancedMode = true)
        )
        val bip70 = "dash:$coreAddress?r=https://example.com/invoice"
        assertEquals(
            AdvancedScanAction.PaymentRequest(bip70),
            AdvancedSendViewModel.scanActionFor(bip70, network, true, connect, advancedMode = true)
        )
        val uri = "dash:$coreAddress?amount=1"
        assertEquals(AdvancedScanAction.ExternalSend(uri), AdvancedSendViewModel.scanActionFor(uri, network, true, connect, advancedMode = true))
        assertEquals(
            AdvancedScanAction.ExternalSend(identityId),
            AdvancedSendViewModel.scanActionFor(identityId, network, true, connect, advancedMode = true)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = true),
            AdvancedSendViewModel.scanActionFor(mainnetCoreAddress, network, true, connect, advancedMode = true)
        )
    }

    @Test
    fun scanAction_routesPlatformAndShieldedCodes() {
        val connect = { _: String -> false }
        // Bare, and as the Receive screen's `dash:<x>?amount=` request.
        for (address in listOf(platformAddress, platformP2shAddress, shieldedAddress)) {
            for (input in listOf(address, "dash:$address?amount=0.5")) {
                assertEquals(
                    input,
                    AdvancedScanAction.ExternalSend(input),
                    AdvancedSendViewModel.scanActionFor(input, network, true, connect, advancedMode = true)
                )
            }
        }
        // Mainnet (dash1…) codes scanned on testnet.
        for (address in listOf(mainnetPlatformAddress, mainnetShieldedAddress)) {
            for (input in listOf(address, "dash:$address?amount=0.5")) {
                assertEquals(
                    input,
                    AdvancedScanAction.Error(wrongNetwork = true),
                    AdvancedSendViewModel.scanActionFor(input, network, true, connect, advancedMode = true)
                )
            }
        }
    }

    @Test
    fun scanAction_withTheSharedPredicate_routesEveryDashConnectCarrier() {
        // The fragment passes DashConnectUri::isConnectUri, as the Basic Send tab does.
        for (input in listOf("dash-key:abc", "dash-st:abc", "dashpay://connect?x=1")) {
            assertEquals(
                AdvancedScanAction.DashConnect(input),
                AdvancedSendViewModel.scanActionFor(input, network, true, DashConnectUri::isConnectUri, advancedMode = true)
            )
        }
        assertEquals(
            AdvancedScanAction.ExternalSend(identityId),
            AdvancedSendViewModel.scanActionFor(identityId, network, true, DashConnectUri::isConnectUri, advancedMode = true)
        )
    }

    // ── review round 1 regressions ───────────────────────────────────────────

    @Test
    fun confirm_aNonMaxSend_paysTheFeeOnTop_andOnlyACoreMaxIsFeeInclusive() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.fee = FeeEstimate(Dash(1_000), exact = false)
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val confirm = requireNotNull(viewModel.uiState.value.confirm)
        assertFalse(confirm.feeIncluded)
        assertEquals(oneDash, confirm.recipientAmount)
        assertEquals(oneDash + Dash(1_000), confirm.total)

        // A Max to a Shielded address pays the pool fee on top.
        val shieldMax = ExternalSendConfirm(
            ExternalSendRequest(SendBalance.CORE, SendDestination.Shielded(shieldedAddress), oneDash, true, WALLET_A),
            FeeEstimate(Dash(52_001), exact = false),
            feeLoading = false
        )
        assertFalse(shieldMax.feeIncluded)
        assertEquals(oneDash, shieldMax.recipientAmount)
        assertEquals(oneDash + Dash(52_001), shieldMax.total)
    }

    @Test
    fun amountLimit_shieldedToCore_isMax_forATypedAmountAndAMaxAlike() {
        // D-60S4-01: the Shielded → Core Max is already what the recipient receives (the Core
        // fee is withdrawn on top of it as of a typed amount), so it bounds both.
        val typed = ExternalSendUIState(
            advancedMode = true,
            step = ExternalSendStep.AMOUNT,
            destination = SendDestination.Core(coreAddress),
            source = SendBalance.SHIELDED,
            amountText = "1",
            balance = Dash.COIN * 2L,
            maxSendable = oneDash
        )
        assertEquals(oneDash, typed.limit)
        assertFalse(typed.exceedsBalance)
        assertTrue(typed.canContinueAmount)
        assertTrue(typed.copy(amountText = "1.00000001").exceedsBalance)
        val max = typed.copy(maxAmount = oneDash)
        assertTrue(max.isMax)
        assertEquals(oneDash, max.limit)
        assertFalse(max.exceedsBalance)
        // Other destinations keep Max as the bound.
        val toShielded = typed.copy(destination = SendDestination.Shielded(shieldedAddress))
        assertEquals(oneDash, toShielded.limit)
    }

    @Test
    fun confirm_withdrawalsToCore_payTheRecipientTheAmount_aShieldedMaxIncluded() {
        val toCore = SendDestination.Core(coreAddress)
        // Shielded → Core, not Max: the Core fee is withdrawn on top (and is part of the fee).
        val shieldedSend = ExternalSendConfirm(
            ExternalSendRequest(SendBalance.SHIELDED, toCore, oneDash, false, WALLET_A),
            // The 2 001-duff pool fee plus the Core fee (27 360 duffs at 144 duffs/byte).
            FeeEstimate(Dash(2_001 + withdrawalCoreFeeDuffs()), exact = false),
            feeLoading = false
        )
        assertEquals(oneDash, shieldedSend.recipientAmount)
        assertEquals(oneDash + Dash(2_001 + withdrawalCoreFeeDuffs()), shieldedSend.total)

        // Shielded → Core Max (D-60S4-01): the same as a typed amount. The recipient gets the
        // Max, and the Total (Max + pool fee + Core fee) is the whole shielded balance.
        val shieldedMax = shieldedSend.copy(request = shieldedSend.request.copy(isMax = true))
        assertFalse(shieldedMax.feeIncluded)
        assertEquals(oneDash, shieldedMax.recipientAmount)
        assertEquals(oneDash + Dash(2_001 + withdrawalCoreFeeDuffs()), shieldedMax.total)
        assertTrue(shieldedMax.canConfirm)

        // Platform / Identity → Core: the recipient gets the confirmed amount.
        for (source in listOf(SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            val confirm = ExternalSendConfirm(
                ExternalSendRequest(source, toCore, oneDash, false, WALLET_A),
                null,
                feeLoading = false
            )
            assertEquals(oneDash, confirm.recipientAmount)
        }
        // Platform / Identity → Core add the fee (unknown → no total).
        assertNull(ExternalSendConfirm(ExternalSendRequest(SendBalance.PLATFORM, toCore, oneDash, false, WALLET_A), null, false).total)
        assertNull(ExternalSendConfirm(ExternalSendRequest(SendBalance.IDENTITY, toCore, oneDash, false, WALLET_A), null, false).total)
    }

    @Test
    fun confirm_platformAndIdentitySources_totalIsAmountPlusFee_approximate() {
        val fee = FeeEstimate(Dash(100_000), exact = false)
        fun confirm(source: SendBalance, destination: SendDestination, isMax: Boolean = false) =
            ExternalSendConfirm(ExternalSendRequest(source, destination, oneDash, isMax, WALLET_A), fee, feeLoading = false)
        val core = SendDestination.Core(coreAddress)
        val platform = SendDestination.Platform(platformAddress)
        val shielded = SendDestination.Shielded(shieldedAddress)
        val identity = SendDestination.Identity(identityId)

        // Every Platform / Identity pair's fee is paid by the source on top of the amount: the
        // Total is amount + fee, and (fee not included, fee inexact) the sheet shows it with "~".
        for ((source, destination) in listOf(
            SendBalance.PLATFORM to core,
            SendBalance.PLATFORM to platform,
            SendBalance.PLATFORM to shielded,
            SendBalance.PLATFORM to identity,
            SendBalance.IDENTITY to core,
            SendBalance.IDENTITY to platform,
            SendBalance.IDENTITY to shielded,
            SendBalance.IDENTITY to identity
        )) {
            for (isMax in listOf(false, true)) {
                val pair = "$source → $destination (max=$isMax)"
                val c = confirm(source, destination, isMax)
                assertFalse(pair, c.feeIncluded)
                assertFalse(pair, requireNotNull(c.fee).exact)
                assertEquals(pair, oneDash, c.recipientAmount)
                assertEquals(pair, oneDash + Dash(100_000), c.total)
                assertTrue(pair, c.canConfirm)
                // No Total while the fee is unknown.
                assertNull(pair, c.copy(fee = null).total)
            }
        }
        // Core and Shielded sources: unchanged, amount + fee.
        for (source in listOf(SendBalance.CORE, SendBalance.SHIELDED)) {
            for (destination in listOf(core, platform, shielded, identity)) {
                assertEquals("$source → $destination", oneDash + Dash(100_000), confirm(source, destination).total)
            }
        }
        // A Core → Core Max still takes the fee out of the amount.
        val coreMax = confirm(SendBalance.CORE, core, isMax = true)
        assertTrue(coreMax.feeIncluded)
        assertEquals(oneDash, coreMax.total)
    }

    @Test
    fun confirm_capturesTheBoundWallet_andTheSendCarriesIt_evenIfAnotherIsBoundLater() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertEquals(WALLET_A, request.expectedWalletIdHex)

        service.walletId = "wallet-b"
        assertTrue(viewModel.submit(request))
        assertEquals(WALLET_A, service.sends.single().expectedWalletIdHex)
    }

    private fun sendOnce(viewModel: ExternalSendViewModel = buildViewModel()): ExternalSendViewModel {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        viewModel.goToAmount(coreAddress)
        viewModel.type("1")
        viewModel.onAmountContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        return viewModel
    }

    @Test
    fun inFlightMarker_isWrittenBeforeTheSend_keptOnSentUntilAcknowledged_clearedOnNotSent() {
        val gate = CompletableDeferred<ExternalSendResult>()
        service.sendGate = gate
        val viewModel = sendOnce()
        assertEquals(1, service.sends.size)
        assertTrue("set before the service runs", marker.value)
        gate.complete(ExternalSendResult.Sent("txid"))
        // Sent keeps the restart protection until the user has seen it.
        assertTrue(marker.value)
        assertEquals(listOf("set"), marker.log)
        // A process death now restarts into the conservative warning, never the editable form.
        assertEquals(ExternalSendExecution.InterruptedByRestart, newExecutor().state.value)

        viewModel.onResultAcknowledged()
        assertFalse(marker.value)
        assertEquals(listOf("set", "clear"), marker.log)
        assertEquals(ExternalSendExecution.Idle, executor.state.value)
        service.sendGate = null
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED)
        marker.log.clear()
        sendOnce()
        assertFalse(marker.value)
        assertEquals(listOf("set", "clear"), marker.log)
    }

    @Test
    fun inFlightMarker_survivesAnUnknownOutcome_untilAcknowledged() {
        for (result in listOf(ExternalSendResult.MayHaveGoneThrough, ExternalSendResult.InterruptedCompletesAutomatically)) {
            marker.value = false
            executor = newExecutor()
            service.sendResult = result
            val viewModel = sendOnce()
            assertTrue(marker.value)
            viewModel.onResultAcknowledged()
            assertFalse(marker.value)
            assertEquals(ExternalSendExecution.Idle, executor.state.value)
        }
    }

    @Test
    fun aDoubleAcknowledgement_clearsOnce_andCannotClearALaterSendsMarker() {
        service.sendResult = ExternalSendResult.Sent("txid")
        val viewModel = sendOnce()
        val clearGate = CompletableDeferred<Unit>()
        marker.clearGate = clearGate

        executor.acknowledge()
        // Claimed: not Idle (no new send yet), no result dialog, the form inert.
        assertEquals(ExternalSendExecution.Acknowledging, executor.state.value)
        assertEquals(ExternalSendStatus.Restoring, viewModel.uiState.value.status)
        executor.acknowledge()
        viewModel.onResultAcknowledged()
        assertEquals(1, marker.clearCalls)
        assertFalse(executor.submit(service.sends.single()))

        clearGate.complete(Unit)
        marker.clearGate = null
        assertEquals(ExternalSendExecution.Idle, executor.state.value)
        assertEquals(1, marker.clearCalls)

        // A later send's marker survives a stale acknowledgement.
        val gate = CompletableDeferred<ExternalSendResult>()
        service.sendGate = gate
        assertTrue(executor.submit(service.sends.single()))
        executor.acknowledge()
        assertTrue(marker.value)
        assertEquals(1, marker.clearCalls)
        gate.complete(ExternalSendResult.MayHaveGoneThrough)
        assertTrue(marker.value)
    }

    // ── Reset Wallet ─────────────────────────────────────────────────────────

    @Test
    fun aWalletWipe_forgetsAnUnacknowledgedOutcome_soTheNextWalletNeitherShowsNorOpensIt() {
        val txId = "0123456789abcdef".repeat(4)
        service.sendResult = ExternalSendResult.Sent(txId)
        sendOnce()
        assertTrue(executor.state.value is ExternalSendExecution.Finished)
        assertTrue(marker.value)

        runBlocking { executor.forgetWalletState() }

        assertEquals(ExternalSendExecution.Idle, executor.state.value)
        assertFalse(marker.value)
        val next = buildViewModel()
        assertEquals(ExternalSendStatus.Idle, next.uiState.value.status)
        assertNull(next.openTransactionResult.value)
        // The executor is free for the next wallet.
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED)
        assertTrue(executor.submit(service.sends.single()))
    }

    @Test
    fun aMarkerWrite_resumingAfterAWipe_sendsNothing_andLeavesTheMarkerAlone() {
        val setGate = CompletableDeferred<Unit>()
        marker.setGate = setGate
        sendOnce()
        assertTrue(executor.state.value is ExternalSendExecution.Sending)

        runBlocking { executor.forgetWalletState() }
        val clearsAfterWipe = marker.clearCalls
        // The marker write lands after the wipe; it may now be the next wallet's send's.
        setGate.complete(Unit)
        marker.setGate = null

        assertTrue(service.sends.isEmpty())
        assertTrue(marker.value)
        assertEquals(clearsAfterWipe, marker.clearCalls)
        assertEquals(ExternalSendExecution.Idle, executor.state.value)
    }

    @Test
    fun aSendOfTheWipedWallet_completingLate_neverPublishes_norTouchesTheNextWalletsMarker() {
        val lateResults = listOf(
            ExternalSendResult.Sent("ab".repeat(32)),
            ExternalSendResult.NotSent(NotSentReason.GENERIC)
        )
        for (late in lateResults) {
            marker.value = false
            executor = newExecutor()
            val gate = CompletableDeferred<ExternalSendResult>()
            service.sendGate = gate
            sendOnce()
            assertTrue(executor.state.value is ExternalSendExecution.Sending)

            runBlocking { executor.forgetWalletState() }
            assertEquals(ExternalSendExecution.Idle, executor.state.value)
            assertFalse(marker.value)
            // The next wallet's send has written its own marker by the time the old one returns.
            marker.value = true
            val clearsBefore = marker.clearCalls

            gate.complete(late)
            assertEquals("$late", ExternalSendExecution.Idle, executor.state.value)
            assertTrue("$late", marker.value)
            assertEquals("$late", clearsBefore, marker.clearCalls)
            service.sendGate = null
        }
    }

    // ── the transaction result screen (a Sent with its txid) ─────────────────

    private val lockTxId = "0123456789abcdef".repeat(4)

    @Test
    fun sentWithItsTxId_opensTheTransactionResult_onceUntilAcknowledged() {
        val gate = CompletableDeferred<ExternalSendResult>()
        service.sendGate = gate
        val viewModel = sendOnce()
        assertNull("nothing while sending", viewModel.openTransactionResult.value)

        gate.complete(ExternalSendResult.Sent(lockTxId))
        assertEquals(lockTxId, viewModel.uiState.value.openTransactionResult)
        assertEquals(lockTxId, viewModel.openTransactionResult.value)
        assertTrue(viewModel.takeTransactionResult(lockTxId))
        assertFalse("another txid is not the outcome", viewModel.takeTransactionResult("ab".repeat(32)))

        viewModel.onResultAcknowledged()
        // Cleared at once, before the executor settles: never opened twice.
        assertNull(viewModel.uiState.value.openTransactionResult)
        assertNull(viewModel.openTransactionResult.value)
        assertFalse(viewModel.takeTransactionResult(lockTxId))
        assertTrue(viewModel.uiState.value.finished)
        assertEquals(ExternalSendExecution.Idle, executor.state.value)
        assertFalse(marker.value)
    }

    @Test
    fun sentWithItsTxId_isOfferedAgain_toAScreenCreatedBeforeItWasAcknowledged_butNotAfter() {
        service.sendResult = ExternalSendResult.Sent(lockTxId)
        val saved = SavedStateHandle()
        sendOnce(buildViewModel(saved))
        // The user left while it was sending (the executor is app-scoped): a new screen opens it.
        val returned = buildViewModel()
        assertEquals(lockTxId, returned.openTransactionResult.value)

        returned.onResultAcknowledged()
        // A recreation (config change) of the acknowledged screen restores finished: nothing to open.
        val recreated = buildViewModel(SavedStateHandle(mapOf(ExternalSendViewModel.KEY_FINISHED to true)))
        assertNull(recreated.openTransactionResult.value)
        assertNull(buildViewModel().openTransactionResult.value)
    }

    @Test
    fun everyOtherOutcome_keepsTheInScreenResult() {
        val others = listOf(
            ExternalSendResult.Sent(null),
            ExternalSendResult.Sent("txid"),
            ExternalSendResult.Sent(lockTxId.dropLast(1) + "z"),
            ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED),
            ExternalSendResult.MayHaveGoneThrough,
            ExternalSendResult.InterruptedCompletesAutomatically
        )
        for (result in others) {
            executor = newExecutor()
            service.sendResult = result
            val viewModel = sendOnce()
            assertEquals(ExternalSendStatus.Done(result), viewModel.uiState.value.status)
            assertNull("$result", viewModel.uiState.value.openTransactionResult)
            assertNull("$result", viewModel.openTransactionResult.value)
            viewModel.onResultAcknowledged()
            marker.value = false
        }
        // The restart warning has no txid either.
        marker.value = true
        executor = newExecutor()
        assertNull(buildViewModel().uiState.value.openTransactionResult)
    }

    @Test
    fun inFlightMarker_unwritable_sendsNothing() {
        marker.failWrites = true
        sendOnce()
        assertTrue(service.sends.isEmpty())
        assertEquals(
            ExternalSendExecution.Finished(
                ExternalSendRequest(SendBalance.CORE, SendDestination.Core(coreAddress), oneDash, false, WALLET_A),
                ExternalSendResult.NotSent(NotSentReason.GENERIC)
            ),
            executor.state.value
        )
    }

    @Test
    fun aFreshProcess_withTheMarkerSet_showsMayHaveGoneThrough_insteadOfTheEditableForm() {
        // The previous process restored the form; the send it ran left the marker behind.
        val saved = SavedStateHandle()
        service.balances.getValue(SendBalance.CORE).value = twoDash
        buildViewModel(saved).apply {
            goToAmount(coreAddress)
            type("1")
        }
        marker.value = true
        executor = newExecutor()

        val restored = buildViewModel(saved)
        assertEquals(
            ExternalSendStatus.Done(ExternalSendResult.MayHaveGoneThrough, afterRestart = true),
            restored.uiState.value.status
        )
        assertFalse(restored.uiState.value.canContinueAmount)
        restored.onAmountContinue()
        assertNull(restored.confirmedRequest())
        assertEquals(
            R.string.external_send_ambiguous_after_restart_message,
            resultContentFor(ExternalSendResult.MayHaveGoneThrough, afterRestart = true).message
        )

        restored.onResultAcknowledged()
        assertFalse(marker.value)
        assertEquals(ExternalSendStatus.Idle, restored.uiState.value.status)
    }

    @Test
    fun aFreshProcess_withAnUnreadableMarker_failsClosed() {
        marker.failReads = true
        executor = newExecutor()
        assertEquals(ExternalSendExecution.InterruptedByRestart, executor.state.value)
    }

    private val usd100 = ExchangeRate("USD", "100")

    @Test
    fun switchingCurrency_neverChangesTheAmount_untilTheUserEditsIt() {
        val viewModel = buildViewModel(rate = usd100)
        viewModel.goToAmount(coreAddress)
        viewModel.type("0.12345678")
        val exact = Dash(12_345_678)
        assertEquals(exact, viewModel.uiState.value.amount)

        viewModel.onCurrencySelected(dashMode = false)
        assertEquals("12.35", viewModel.uiState.value.amountText)
        assertEquals(exact, viewModel.uiState.value.amount)
        viewModel.onCurrencySelected(dashMode = true)
        assertEquals(exact, viewModel.uiState.value.amount)
        assertEquals("0.12345678", viewModel.uiState.value.amountText)

        // An edit re-parses what is on show.
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.onKeyInput("back")
        assertNull(viewModel.uiState.value.pinnedAmount)
        assertEquals(Dash(12_300_000), viewModel.uiState.value.amount)
    }

    @Test
    fun aUriAmount_staysExactAcrossACurrencySwitch() {
        val viewModel = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to "dash:$coreAddress?amount=0.12345678")),
            rate = usd100
        )
        viewModel.onCurrencySelected(dashMode = false)
        assertEquals(Dash(12_345_678), viewModel.uiState.value.amount)
    }

    @Test
    fun max_followsTheSource_acrossACurrencySwitch() {
        val shieldedMax = Dash(123_456_789)
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.SHIELDED] = shieldedMax
        service.max[SendBalance.PLATFORM] = oneDash
        val viewModel = buildViewModel(rate = usd100)
        viewModel.goToAmount(platformP2shAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.onMaxClick()
        viewModel.onCurrencySelected(dashMode = false)
        assertEquals(shieldedMax, viewModel.uiState.value.amount)

        viewModel.onSourceSelected(SendBalance.PLATFORM)
        with(viewModel.uiState.value) {
            assertTrue(isMax)
            assertFalse(dashMode)
            assertEquals(oneDash, amount)
        }
    }

    @Test
    fun aTypedFiatAmountTooLargeToHold_isNoAmount() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val viewModel = buildViewModel(rate = usd100)
        viewModel.goToAmount(coreAddress)
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("184467440737.10") // more units than a Long holds: it wrapped to 0.00004483 DASH
        assertEquals("184467440737.10", viewModel.uiState.value.amountText)
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun aCurrencyChange_hidesThePinnedOrMaxAmount_untilARateInTheNewCurrency() {
        service.balances.getValue(SendBalance.CORE).value = Dash.COIN * 3L
        service.max[SendBalance.CORE] = twoDash
        fun copyOf(saved: SavedStateHandle) = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })
        for (max in listOf(false, true)) {
            currency.tryEmit("USD")
            val rates = MutableStateFlow<ExchangeRate?>(usd100)
            val saved = SavedStateHandle()
            val viewModel = buildViewModel(saved, rates = rates)
            viewModel.goToAmount(coreAddress)
            if (max) viewModel.onMaxClick() else viewModel.type("2")
            viewModel.onCurrencySelected(dashMode = false)
            // The same currency again, and its rate lost: the number still stands.
            currency.tryEmit("USD")
            rates.value = null
            assertEquals("200.00", viewModel.uiState.value.amountText)
            assertTrue(viewModel.uiState.value.canContinueAmount)
            // As does a restored one: its currency is read for the first time.
            with(buildViewModel(copyOf(saved)).uiState.value) {
                assertEquals("200.00", amountText)
                assertTrue(canContinueAmount)
            }

            // The new currency's flow first emits the old currency's rate, then none.
            rates.value = usd100
            currency.tryEmit("EUR")
            val atLateRate = viewModel.uiState.value
            rates.value = null
            assertFalse(viewModel.uiState.value.canContinueAmount)
            assertEquals("0", viewModel.uiState.value.amountText)
            assertEquals(twoDash, viewModel.uiState.value.amount)
            assertNull(atLateRate.rate)
            assertEquals("0", atLateRate.amountText)
            assertFalse(buildViewModel(copyOf(saved)).uiState.value.canContinueAmount)

            rates.value = ExchangeRate("EUR", "50")
            assertEquals("100.00", viewModel.uiState.value.amountText)
            assertEquals(twoDash, viewModel.uiState.value.amount)
            assertEquals(max, viewModel.uiState.value.isMax)
            assertTrue(viewModel.uiState.value.canContinueAmount)

            // Back to DASH works without a rate too.
            currency.tryEmit("GBP")
            viewModel.onCurrencySelected(dashMode = true)
            assertEquals("2", viewModel.uiState.value.amountText)
            assertTrue(viewModel.uiState.value.canContinueAmount)
        }
    }

    @Test
    fun aTypedFiatAmount_isNoAmount_untilARateInTheNewCurrency() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val rates = MutableStateFlow<ExchangeRate?>(usd100)
        val viewModel = buildViewModel(rates = rates)
        viewModel.goToAmount(coreAddress)
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("50")
        currency.tryEmit("EUR") // its flow still has the USD rate
        assertEquals("50", viewModel.uiState.value.amountText)
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)
        assertFalse(viewModel.uiState.value.canContinueAmount)
        rates.value = ExchangeRate("EUR", "50")
        assertEquals(oneDash, viewModel.uiState.value.amount)
    }

    @Test
    fun aTypedFiatAmount_isNoAmount_atARateTooLargeToHold() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        val rates = MutableStateFlow<ExchangeRate?>(usd100)
        val viewModel = buildViewModel(rates = rates)
        viewModel.goToAmount(coreAddress)
        viewModel.onCurrencySelected(dashMode = false)
        viewModel.type("0.01")
        assertTrue(viewModel.uiState.value.amount.isPositive)
        rates.value = ExchangeRate("USD", "184467440737.09551617") // it wrapped to 0.00000001
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    /** One DASH has a fiat value at the first rate, 2 DASH do not; the others are no usable rate. */
    private val ratesWithNoFiatValue = listOf("90000000000", "0", "-30").map { ExchangeRate("USD", it) }

    @Test
    fun anAmountWithNoFiatValue_isNotSwitchedToFiat() {
        service.balances.getValue(SendBalance.CORE).value = Dash.COIN * 3L
        ratesWithNoFiatValue.forEach { unusable ->
            val viewModel = buildViewModel(rate = unusable)
            viewModel.goToAmount(coreAddress)
            viewModel.type("2")
            assertNull(viewModel.uiState.value.secondaryAmountText)

            viewModel.onCurrencySelected(dashMode = false)
            assertTrue("$unusable", viewModel.uiState.value.dashMode)
            assertEquals("2", viewModel.uiState.value.amountText)
            assertTrue(viewModel.uiState.value.canContinueAmount)
        }
    }

    @Test
    fun aRateWithNoFiatValueForThePinnedOrMaxAmount_blocksContinueInFiat() {
        service.balances.getValue(SendBalance.CORE).value = Dash.COIN * 3L
        service.max[SendBalance.CORE] = twoDash
        for (max in listOf(false, true)) {
            ratesWithNoFiatValue.forEach { unusable ->
                val rates = MutableStateFlow<ExchangeRate?>(usd100)
                val viewModel = buildViewModel(rates = rates)
                viewModel.goToAmount(coreAddress)
                if (max) viewModel.onMaxClick() else viewModel.type("2")
                viewModel.onCurrencySelected(dashMode = false)
                assertEquals("200.00", viewModel.uiState.value.amountText)
                assertTrue(viewModel.uiState.value.canContinueAmount)
                viewModel.onAmountContinue()

                rates.value = unusable
                assertFalse("$unusable max=$max", viewModel.uiState.value.canContinueAmount)
                // An open confirm sheet closes back to the page instead of ignoring Confirm.
                assertNull(viewModel.confirmedRequest())
                assertNull(viewModel.uiState.value.confirm)

                viewModel.onCurrencySelected(dashMode = true)
                assertEquals("2", viewModel.uiState.value.amountText)
                assertEquals(twoDash, viewModel.uiState.value.amount)
                assertTrue(viewModel.uiState.value.canContinueAmount)
            }
        }
    }

    @Test
    fun aPinnedAmount_isRenderedAgainAtANewRate_andKeptWithoutOne() {
        service.balances.getValue(SendBalance.CORE).value = Dash.COIN * 3L
        service.max[SendBalance.CORE] = twoDash
        val rates = MutableStateFlow<ExchangeRate?>(usd100)
        val viewModel = buildViewModel(rates = rates)
        viewModel.goToAmount(coreAddress)
        viewModel.type("2")
        viewModel.onCurrencySelected(dashMode = false)
        rates.value = ExchangeRate("USD", "50")
        assertEquals("100.00", viewModel.uiState.value.amountText)
        assertEquals(twoDash, viewModel.uiState.value.amount)

        rates.value = null
        assertEquals("100.00", viewModel.uiState.value.amountText)
        assertTrue(viewModel.uiState.value.canContinueAmount)
        viewModel.onMaxClick() // nothing can be rendered: the page shows 0
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun aRestoredFiatAmount_isRenderedAtTheRateNow_orBlocked() {
        service.balances.getValue(SendBalance.CORE).value = Dash.COIN * 3L
        val saved = SavedStateHandle()
        val first = buildViewModel(saved, rate = usd100)
        first.goToAmount(coreAddress)
        first.type("2")
        first.onCurrencySelected(dashMode = false)

        val restored = buildViewModel(saved, rate = ExchangeRate("USD", "50"))
        assertEquals(twoDash, restored.uiState.value.amount)
        assertEquals("100.00", restored.uiState.value.amountText)
        assertTrue(restored.uiState.value.canContinueAmount)

        val blocked = buildViewModel(saved, rate = ExchangeRate("USD", "90000000000"))
        assertEquals(twoDash, blocked.uiState.value.amount)
        assertFalse(blocked.uiState.value.canContinueAmount)
    }

    // ── Max follows a source change ──────────────────────────────────────────

    private val coreMax = Dash(3_064_752)
    private val shieldedMax = Dash(1_500_000)

    /**
     * Core and Shielded funded, each with its own Max; [platformAddress] paid from Core, which
     * the user picks (the destination's own kind, Platform, is the default).
     */
    private fun maxOnCore(saved: SavedStateHandle = SavedStateHandle()): ExternalSendViewModel {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.CORE] = coreMax
        service.max[SendBalance.SHIELDED] = shieldedMax
        val viewModel = buildViewModel(saved)
        viewModel.goToAmount(platformAddress)
        viewModel.onSourceSelected(SendBalance.CORE)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        viewModel.onMaxClick()
        assertEquals(coreMax, viewModel.uiState.value.amount)
        return viewModel
    }

    @Test
    fun maxThenSwitchingSource_becomesTheNewSourcesMax() {
        val gate = CompletableDeferred<Unit>()
        service.maxGates[SendBalance.SHIELDED] = gate
        val viewModel = maxOnCore()

        viewModel.onSourceSelected(SendBalance.SHIELDED)
        // While the new source's Max is read, nothing is sendable: never the old source's Max.
        with(viewModel.uiState.value) {
            assertTrue(maxPending)
            assertFalse(isMax)
            assertEquals(Dash.ZERO, amount)
            assertEquals("0", amountText)
            assertFalse(canContinueAmount)
        }

        gate.complete(Unit)
        with(viewModel.uiState.value) {
            assertFalse(maxPending)
            assertTrue(isMax)
            assertEquals(shieldedMax, amount)
            assertEquals(shieldedMax.toKeypadString(), amountText)
            assertTrue(canContinueAmount)
        }
        viewModel.onAmountContinue()
        val request = viewModel.uiState.value.confirm?.request
        assertEquals(SendBalance.SHIELDED, request?.source)
        assertEquals(shieldedMax, request?.amount)
        assertEquals(true, request?.isMax)
    }

    @Test
    fun maxThenSwitchingToASourceWithNoMax_clearsTheAmount() {
        val viewModel = maxOnCore()
        service.max[SendBalance.PLATFORM] = null

        // Balance not known yet: Max is still pending.
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        assertTrue(viewModel.uiState.value.maxPending)
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)

        // Known balance, no Max (fee unknown): the pending Max is dropped, the amount stays zero.
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        with(viewModel.uiState.value) {
            assertFalse(maxPending)
            assertFalse(isMax)
            assertEquals(Dash.ZERO, amount)
            assertEquals("0", amountText)
            assertNull(pinnedAmount)
            assertFalse(canContinueAmount)
        }
    }

    @Test
    fun typingWhileMaxIsPending_cancelsIt() {
        val gate = CompletableDeferred<Unit>()
        service.maxGates[SendBalance.SHIELDED] = gate
        val viewModel = maxOnCore()
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        assertTrue(viewModel.uiState.value.maxPending)

        viewModel.type("1")
        assertFalse(viewModel.uiState.value.maxPending)
        assertEquals(oneDash, viewModel.uiState.value.amount)

        gate.complete(Unit)
        with(viewModel.uiState.value) {
            assertFalse(isMax)
            assertEquals(shieldedMax, maxSendable)
            assertEquals(oneDash, amount)
        }
    }

    @Test
    fun aKeyTheKeypadRejects_stillCancelsAPendingMax() {
        service.maxGates[SendBalance.SHIELDED] = CompletableDeferred()
        val viewModel = maxOnCore()
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.onKeyInput("back")
        assertFalse(viewModel.uiState.value.maxPending)
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)
    }

    @Test
    fun aStaleSourcesMax_isIgnored() {
        val shieldedGate = CompletableDeferred<Unit>()
        val platformGate = CompletableDeferred<Unit>()
        service.maxGates[SendBalance.SHIELDED] = shieldedGate
        service.maxGates[SendBalance.PLATFORM] = platformGate
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.PLATFORM] = oneDash
        val viewModel = maxOnCore()

        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        shieldedGate.complete(Unit)
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.PLATFORM, source)
            assertTrue(maxPending)
            assertNull(maxSendable)
            assertEquals(Dash.ZERO, amount)
        }

        platformGate.complete(Unit)
        with(viewModel.uiState.value) {
            assertFalse(maxPending)
            assertTrue(isMax)
            assertEquals(oneDash, amount)
        }
    }

    @Test
    fun switchingSourceWithoutMax_keepsTheTypedAmount() {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = shieldedMax
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        viewModel.type("0.5")

        viewModel.onSourceSelected(SendBalance.SHIELDED)
        with(viewModel.uiState.value) {
            assertFalse(maxPending)
            assertFalse(isMax)
            assertEquals("0.5", amountText)
            assertEquals(Dash(50_000_000), amount)
        }
    }

    @Test
    fun aPendingMax_survivesProcessDeath_andResolvesOnRestore() {
        val saved = SavedStateHandle()
        service.maxGates[SendBalance.SHIELDED] = CompletableDeferred()
        val first = maxOnCore(saved)
        first.onSourceSelected(SendBalance.SHIELDED)
        assertTrue(first.uiState.value.maxPending)
        assertEquals(true, saved.get<Boolean>(ExternalSendViewModel.KEY_MAX_PENDING))
        assertNull(saved.get<Long>(ExternalSendViewModel.KEY_MAX_DUFFS))

        // The new process reads the Shielded Max at once, before the pending Max is restored.
        service.maxGates.remove(SendBalance.SHIELDED)
        val restored = buildViewModel(saved)
        with(restored.uiState.value) {
            assertEquals(SendBalance.SHIELDED, source)
            assertFalse(maxPending)
            assertTrue(isMax)
            assertEquals(shieldedMax, amount)
        }
        assertEquals(false, saved.get<Boolean>(ExternalSendViewModel.KEY_MAX_PENDING))
        assertEquals(shieldedMax.duffs, saved.get<Long>(ExternalSendViewModel.KEY_MAX_DUFFS))
    }

    @Test
    fun maxFollowsTheSource_whenAnAutomaticPickReplacesTheUsersSource() {
        service.hasIdentity.value = true
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.IDENTITY).value = twoDash
        service.max[SendBalance.CORE] = coreMax
        service.max[SendBalance.IDENTITY] = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.IDENTITY, viewModel.uiState.value.source)
        viewModel.onMaxClick()
        assertEquals(oneDash, viewModel.uiState.value.amount)

        // The identity goes away: the source falls back to Core (the destination's kind), and so does Max.
        service.hasIdentity.value = false
        with(viewModel.uiState.value) {
            assertEquals(SendBalance.CORE, source)
            assertTrue(isMax)
            assertEquals(coreMax, amount)
        }
    }

    @Test
    fun aNonCoreAmountRequest_opensTheAmountStep_withItsAmount() {
        val viewModel = buildViewModel(
            SavedStateHandle(mapOf(ExternalSendViewModel.ARG_PREFILL to "dash:$platformAddress?amount=0.5"))
        )
        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(SendDestination.Platform(platformAddress), destination)
            assertEquals(Dash(50_000_000), amount)
        }
    }

    @Test
    fun scanAction_inBasicMode_paysAnIdentityThroughTheContactFlow() {
        val connect = { _: String -> false }
        assertEquals(
            AdvancedScanAction.PayToUser(identityId),
            AdvancedSendViewModel.scanActionFor(identityId, network, true, connect, advancedMode = false)
        )
        // Advanced mode keeps the external send (an identity top-up).
        assertEquals(
            AdvancedScanAction.ExternalSend(identityId),
            AdvancedSendViewModel.scanActionFor(identityId, network, true, connect, advancedMode = true)
        )
        // An identity funding link (Identity → Specify amount) is not a bare ID: the contact
        // flow would pay a Core address without the amount, so it takes External Send, which
        // says in Basic mode that it needs Advanced mode.
        for (link in listOf("dash:$identityId?amount=1", "DASH:$identityId", " dash:$identityId ")) {
            assertEquals(
                link,
                AdvancedScanAction.ExternalSend(link),
                AdvancedSendViewModel.scanActionFor(link, network, true, connect, advancedMode = false)
            )
        }
        // Every other destination routes the same in both modes; Basic mode's External Send
        // refuses a Platform address itself.
        for (input in listOf(coreAddress, shieldedAddress, platformAddress)) {
            assertEquals(
                input,
                AdvancedScanAction.ExternalSend(input),
                AdvancedSendViewModel.scanActionFor(input, network, true, connect, advancedMode = false)
            )
        }
    }

    @Test
    fun scanAction_keepsEveryInvoiceFormatOnTheBasicPath() {
        val connect = { _: String -> false }
        for (invoice in listOf(
            "pay:?r=https://example.com/invoice",
            "DASH:-ABCDEF",
            "dash:?r=https://example.com/invoice",
            "dash:$shieldedAddress?r=https://example.com/invoice",
            // A Bluetooth address: only that flow uses it.
            "dash:$coreAddress?bt=001122334455"
        )) {
            assertEquals(invoice, AdvancedScanAction.PaymentRequest(invoice), AdvancedSendViewModel.scanActionFor(invoice, network, true, connect, advancedMode = true))
        }
        // A username alone classifies as a destination; a contact who wrote to us is routed to
        // the contact payment flow before this (ContactPayeeLookup).
        val contactLink = "dash:$coreAddress?user=alice"
        assertEquals(
            AdvancedScanAction.ExternalSend(contactLink),
            AdvancedSendViewModel.scanActionFor(contactLink, network, true, connect, advancedMode = true)
        )
        val request = "dash:$shieldedAddress?amount=1"
        assertEquals(AdvancedScanAction.ExternalSend(request), AdvancedSendViewModel.scanActionFor(request, network, true, connect, advancedMode = true))
        // A label is not kept by the older screen, so a labelled Core link is an external send.
        val labelled = "dash:$coreAddress?amount=1&label=Alice"
        assertEquals(AdvancedScanAction.ExternalSend(labelled), AdvancedSendViewModel.scanActionFor(labelled, network, true, connect, advancedMode = true))
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = true),
            AdvancedSendViewModel.scanActionFor("dash:$mainnetCoreAddress", network, true, connect, advancedMode = true)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = false),
            AdvancedSendViewModel.scanActionFor("bitcoin:abc", network, true, connect, advancedMode = true)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = false),
            AdvancedSendViewModel.scanActionFor("3QJmnh", network, true, connect, advancedMode = true)
        )
    }

    @Test
    fun anInterruptedCoreToPlatformSend_isResumed_whenTheExecutorStarts_andEachTimeTheScreenOpens() {
        // setUp's executor ran one sweep.
        assertEquals(1, service.platformResumes)
        buildViewModel()
        assertEquals(2, service.platformResumes)
        buildViewModel()
        assertEquals(3, service.platformResumes)
    }

    // ── amount entry: insufficient funds and the pair minimums ───────────────

    /** An amount page for [source] → [destination] with [amount] typed, 2 DASH balance and Max. */
    private fun amountState(
        source: SendBalance,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean = false
    ) = ExternalSendUIState(
        advancedMode = true,
        step = ExternalSendStep.AMOUNT,
        destination = destination,
        source = source,
        hasIdentity = true,
        destinationIsOwnIdentity = false,
        identityResolution = IdentityResolution.Found("alice"),
        amountText = amount.toKeypadString(),
        maxAmount = if (isMax) amount else null,
        balance = twoDash,
        maxSendable = if (isMax) amount else oneDash
    )

    private fun assertBelowMinimum(state: ExternalSendUIState, minimum: Long) {
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(minimum)), state.amountProblem)
        assertFalse(state.canContinueAmount)
    }

    private fun assertAllowed(state: ExternalSendUIState) {
        assertNull(state.amountProblem)
        assertTrue(state.canContinueAmount)
    }

    @Test
    fun toPlatform_belowThePlatformMinimumOutput_isBlockedAndSaysWhy_fromCorePlatformAndIdentity() {
        val toPlatform = SendDestination.Platform(platformAddress)
        for (source in listOf(SendBalance.CORE, SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            // QA: 400 duffs → Platform reached the confirm sheet and failed there.
            assertBelowMinimum(amountState(source, toPlatform, Dash(400)), 500)
            assertBelowMinimum(amountState(source, toPlatform, Dash(499)), 500)
            assertAllowed(amountState(source, toPlatform, Dash(500)))
        }
        // The unshield has no output minimum.
        assertAllowed(amountState(SendBalance.SHIELDED, toPlatform, Dash(1)))
    }

    @Test
    fun toCore_belowTheWithdrawalMinimum_isBlockedAndSaysWhy_fromShieldedPlatformAndIdentity() {
        val toCore = SendDestination.Core(coreAddress)
        for (source in listOf(SendBalance.SHIELDED, SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            // The Core fee is withdrawn on top: 1 000 + 27 360 = 28 360 duffs, DPP's minimum.
            assertBelowMinimum(amountState(source, toCore, Dash(999)), 1_000)
            assertAllowed(amountState(source, toCore, Dash(1_000)))
        }
        // Core → Core is no withdrawal.
        assertAllowed(amountState(SendBalance.CORE, toCore, Dash(999)))
    }

    @Test
    fun shieldedToCoreMax_isTheRecipientAmount_soTheTypedMinimumApplies() {
        // D-60S4-01: the Max is what the recipient receives, the Core fee withdrawn on top.
        val toCore = SendDestination.Core(coreAddress)
        assertBelowMinimum(amountState(SendBalance.SHIELDED, toCore, Dash(999), isMax = true), 1_000)
        assertAllowed(amountState(SendBalance.SHIELDED, toCore, Dash(1_000), isMax = true))
        assertAllowed(amountState(SendBalance.PLATFORM, toCore, Dash(1_000), isMax = true))
    }

    @Test
    fun platformToIdentity_belowTheIdentityFundingMinimum_isBlocked() {
        val toIdentity = SendDestination.Identity(identityId)
        assertBelowMinimum(amountState(SendBalance.PLATFORM, toIdentity, Dash(199)), 200)
        assertAllowed(amountState(SendBalance.PLATFORM, toIdentity, Dash(200)))
        assertAllowed(amountState(SendBalance.SHIELDED, toIdentity, Dash(1)))
    }

    @Test
    fun aZeroAmount_showsNoProblem() {
        val state = amountState(SendBalance.CORE, SendDestination.Platform(platformAddress), Dash.ZERO)
        assertNull(state.amountProblem)
        assertFalse(state.canContinueAmount)
    }

    @Test
    fun anAmountAboveTheBalance_isInsufficient_evenWhileTheMaxThatBoundsThePairIsUnknown() {
        // QA: 9.5 DASH typed against 2.7112818 on Platform → Core; Max unknown.
        for (destination in listOf(SendDestination.Core(coreAddress), SendDestination.Identity(identityId))) {
            val state = amountState(SendBalance.PLATFORM, destination, Dash(950_000_000L))
                .copy(balance = Dash(271_128_180L), maxSendable = null)
            assertNull(state.limit)
            assertTrue(state.exceedsBalance)
            assertEquals(AmountEntryProblem.InsufficientFunds, state.amountProblem)
            assertFalse(state.canContinueAmount)
            // Under the balance it stays blocked (unknown Max), with nothing claimed.
            val under = state.copy(amountText = "1")
            assertFalse(under.exceedsBalance)
            assertNull(under.amountProblem)
            assertFalse(under.canContinueAmount)
        }
        // A pair bounded by its known Max: above the Max is insufficient too.
        val overMax = amountState(SendBalance.SHIELDED, SendDestination.Shielded(shieldedAddress), Dash.COIN * 3L)
        assertEquals(AmountEntryProblem.InsufficientFunds, overMax.amountProblem)
    }

    @Test
    fun insufficientFunds_isReportedBeforeTheMinimum() {
        val state = amountState(SendBalance.PLATFORM, SendDestination.Platform(platformAddress), Dash(400))
            .copy(balance = Dash(300), maxSendable = null)
        assertEquals(AmountEntryProblem.InsufficientFunds, state.amountProblem)
        assertFalse(state.canContinueAmount)
    }

    @Test
    fun aTypedAmountBelowThePlatformMinimum_neverOpensTheConfirmSheet() {
        service.balances.getValue(SendBalance.CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        viewModel.onSourceSelected(SendBalance.CORE)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        viewModel.type("0.000004")
        assertEquals(AmountEntryProblem.BelowMinimum(Dash(500)), viewModel.uiState.value.amountProblem)
        assertFalse(viewModel.uiState.value.canContinueAmount)
        viewModel.onAmountContinue()
        assertNull(viewModel.uiState.value.confirm)

        // Exactly the minimum: Continue opens the sheet.
        viewModel.onKeyInput("back_long")
        assertNull(viewModel.uiState.value.amountProblem)
        viewModel.type("0.000005")
        assertNull(viewModel.uiState.value.amountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)
        viewModel.onAmountContinue()
        assertEquals(Dash(500), viewModel.uiState.value.confirm?.request?.amount)
    }

    @Test
    fun amountEntryProblem_order_zeroThenInsufficientThenMinimum() {
        val minimum = Dash(500)
        assertNull(amountEntryProblem(Dash.ZERO, insufficient = true, minimum = minimum))
        assertEquals(AmountEntryProblem.InsufficientFunds, amountEntryProblem(Dash(1), true, minimum))
        assertEquals(AmountEntryProblem.BelowMinimum(minimum), amountEntryProblem(Dash(499), false, minimum))
        assertNull(amountEntryProblem(Dash(500), false, minimum))
        assertNull(amountEntryProblem(Dash(1), false, null))
    }

    // ── amount entry: the Core identity top-up minimum (a new lock only) ─────

    private val otherIdentityId = Base58.encode(ByteArray(32) { (it + 1).toByte() })

    /** Core → the user's own identity [id] on the amount page, 1 DASH on Core. */
    private fun coreTopUpViewModel(id: String = identityId): ExternalSendViewModel {
        service.ownIdentity = true
        service.balances.getValue(SendBalance.CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(id)
        assertEquals(SendBalance.CORE, viewModel.uiState.value.source)
        assertEquals(SendSupport.SUPPORTED, viewModel.uiState.value.supportOf(SendBalance.CORE))
        return viewModel
    }

    @Test
    fun coreToIdentity_aFreshTopUpBelowTheTopUpMinimum_isBlockedAndSaysWhy_andNeverOpensTheSheet() {
        service.topUpRoute = CoreTopUpRoute.NEW_LOCK
        val viewModel = coreTopUpViewModel()
        assertEquals(listOf(identityId), service.topUpRouteReads)
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.uiState.value.coreTopUpRoute)
        // 50 499 duffs: reached the confirm sheet and failed at send time before.
        viewModel.type("0.00050499")
        assertEquals(
            AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)),
            viewModel.uiState.value.amountProblem
        )
        assertFalse(viewModel.uiState.value.canContinueAmount)
        viewModel.onAmountContinue()
        assertNull(viewModel.uiState.value.confirm)

        // Exactly the minimum: Continue opens the sheet.
        viewModel.onKeyInput("back_long")
        viewModel.type("0.000505")
        assertNull(viewModel.uiState.value.amountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)
        viewModel.onAmountContinue()
        assertEquals(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS), viewModel.uiState.value.confirm?.request?.amount)
    }

    @Test
    fun coreToIdentity_withAResumableLock_isNotHeldToTheTopUpMinimum() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        val viewModel = coreTopUpViewModel()
        viewModel.type("0.0001")
        assertNull(viewModel.uiState.value.amountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)
        viewModel.onAmountContinue()
        assertEquals(Dash(10_000), viewModel.uiState.value.confirm?.request?.amount)
    }

    @Test
    fun coreToIdentity_anUnknownRoute_isNotBlocked_theSendDecides() {
        service.topUpRoute = CoreTopUpRoute.UNKNOWN
        val viewModel = coreTopUpViewModel()
        viewModel.type("0.0001")
        assertNull(viewModel.uiState.value.amountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun coreToIdentity_whileTheRouteIsUnread_aBelowMinimumAmountIsNotBlocked_untilANewLockIsKnown() {
        // A read that never returns (SDK not started) must not leave Continue off without a word:
        // an unread route is unknown, and the send decides.
        val gate = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGates[identityId] = gate
        val viewModel = coreTopUpViewModel()
        assertNull(viewModel.uiState.value.coreTopUpRoute)
        viewModel.type("0.0001")
        assertNull(viewModel.uiState.value.amountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)

        // Once a new lock is known, the same amount is blocked and says why.
        gate.complete(CoreTopUpRoute.NEW_LOCK)
        assertEquals(
            AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)),
            viewModel.uiState.value.amountProblem
        )
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun coreToIdentity_aRouteReadForAnEarlierIdentity_neverAppliesToTheNewOne() {
        val first = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGates[identityId] = first
        val viewModel = coreTopUpViewModel()
        // The user goes back and picks another own identity, which has a resumable lock.
        service.topUpRouteGates[otherIdentityId] = CompletableDeferred(CoreTopUpRoute.RESUMES_LOCK)
        viewModel.onBack()
        viewModel.goToAmount(otherIdentityId)
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, viewModel.uiState.value.coreTopUpRoute)
        // The first identity's late answer is dropped.
        first.complete(CoreTopUpRoute.NEW_LOCK)
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, viewModel.uiState.value.coreTopUpRoute)
        viewModel.type("0.0001")
        assertNull(viewModel.uiState.value.amountProblem)
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun coreToIdentity_aNotSentOutcome_readsTheRouteAgain() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED)
        val viewModel = coreTopUpViewModel()
        viewModel.type("0.0001")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        // The earlier lock was completed instead: the next top-up builds a new one.
        service.topUpRoute = CoreTopUpRoute.NEW_LOCK
        viewModel.onResultAcknowledged()
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.uiState.value.coreTopUpRoute)
        assertEquals(
            AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)),
            viewModel.uiState.value.amountProblem
        )
        assertFalse(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun theTopUpMinimum_appliesOnlyToCoreToIdentity() {
        val toIdentity = SendDestination.Identity(identityId)
        for (source in listOf(SendBalance.PLATFORM, SendBalance.SHIELDED)) {
            val state = amountState(source, toIdentity, Dash(10_000)).copy(coreTopUpRoute = CoreTopUpRoute.NEW_LOCK)
            assertNull(state.amountProblem)
            assertTrue(state.canContinueAmount)
        }
        val toPlatform = amountState(SendBalance.CORE, SendDestination.Platform(platformAddress), Dash(10_000))
            .copy(coreTopUpRoute = CoreTopUpRoute.NEW_LOCK)
        assertNull(toPlatform.amountProblem)
        assertTrue(toPlatform.canContinueAmount)
    }

    // ── Continue never waits; it re-reads the Core top-up route ──────────────

    /** Core → own identity with a sub-minimum amount typed, the first route read held open. */
    private fun pendingCoreTopUp(): Pair<ExternalSendViewModel, CompletableDeferred<CoreTopUpRoute>> {
        val gate = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGates[identityId] = gate
        val viewModel = coreTopUpViewModel()
        viewModel.type("0.0001")
        assertNull(viewModel.uiState.value.coreTopUpRoute)
        assertTrue(viewModel.uiState.value.canContinueAmount)
        return viewModel to gate
    }

    @Test
    fun continue_opensTheSheetAtOnce_withTheRouteUnreadOrUnknown() {
        val (unread, _) = pendingCoreTopUp()
        unread.onAmountContinue()
        assertEquals(Dash(10_000), unread.uiState.value.confirm?.request?.amount)

        service.topUpRouteGates.clear()
        service.topUpRoute = CoreTopUpRoute.UNKNOWN
        val unknown = coreTopUpViewModel()
        unknown.type("0.0001")
        unknown.onAmountContinue()
        assertEquals(Dash(10_000), unknown.uiState.value.confirm?.request?.amount)
    }

    @Test
    fun continue_readsTheRouteAgain_soACachedUnknownIsRefreshed() {
        service.topUpRoute = CoreTopUpRoute.UNKNOWN
        val viewModel = coreTopUpViewModel()
        assertEquals(CoreTopUpRoute.UNKNOWN, viewModel.uiState.value.coreTopUpRoute)
        val reads = service.topUpRouteReads.size
        viewModel.type("0.0001")
        // An identity attached since: the next top-up builds a new lock.
        service.topUpRoute = CoreTopUpRoute.NEW_LOCK
        viewModel.onAmountContinue()
        assertEquals(reads + 1, service.topUpRouteReads.size)
        assertEquals(CoreTopUpRoute.NEW_LOCK, viewModel.uiState.value.coreTopUpRoute)
        // The sheet opened at once; Confirm now takes the user back to the page, which says why.
        assertNull(viewModel.confirmedRequest())
        assertNull(viewModel.uiState.value.confirm)
        assertEquals(
            AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)),
            viewModel.uiState.value.amountProblem
        )
        assertTrue(service.sends.isEmpty())
    }

    @Test
    fun continue_onlyReadsTheRouteForCoreToIdentity() {
        service.balances.getValue(SendBalance.CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        viewModel.onSourceSelected(SendBalance.CORE)
        viewModel.type("0.001")
        viewModel.onAmountContinue()
        assertNotNull(viewModel.uiState.value.confirm)
        assertTrue(service.topUpRouteReads.isEmpty())
    }

    @Test
    fun aNewLockLandingWhileTheSheetIsOpen_closesItOnConfirm_neverADeadConfirm() {
        val (viewModel, _) = pendingCoreTopUp()
        val fresh = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGates[identityId] = fresh
        viewModel.onAmountContinue()
        assertNotNull(viewModel.uiState.value.confirm)
        fresh.complete(CoreTopUpRoute.NEW_LOCK)
        assertNull(viewModel.confirmedRequest())
        assertNull(viewModel.uiState.value.confirm)
        assertEquals(
            AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)),
            viewModel.uiState.value.amountProblem
        )
        assertTrue(service.sends.isEmpty())
    }

    @Test
    fun aNewLockLandingDuringAuthentication_refusesTheSubmit_andClosesTheSheet() {
        val (viewModel, _) = pendingCoreTopUp()
        val fresh = CompletableDeferred<CoreTopUpRoute>()
        service.topUpRouteGates[identityId] = fresh
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        fresh.complete(CoreTopUpRoute.NEW_LOCK)
        assertFalse(viewModel.submit(request))
        assertNull(viewModel.uiState.value.confirm)
        assertTrue(service.sends.isEmpty())
    }

    @Test
    fun confirmWhileTheFreshReadIsInFlight_proceeds_theSendTimeCheckIsTheBackstop() {
        val (viewModel, _) = pendingCoreTopUp()
        service.topUpRouteGates[identityId] = CompletableDeferred()
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertTrue(viewModel.submit(request))
        assertEquals(listOf(request), service.sends.map { it.copy(coreMaxFee = null) })
    }

    @Test
    fun editingTheAmountThenContinue_alwaysOpensTheSheet_andNothingOpensWithoutATap() {
        val (viewModel, gate) = pendingCoreTopUp()
        viewModel.onAmountContinue()
        viewModel.onDismissConfirm()
        viewModel.type("1")
        gate.complete(CoreTopUpRoute.RESUMES_LOCK)
        // A route landing never opens a sheet by itself.
        assertNull(viewModel.uiState.value.confirm)
        viewModel.onKeyInput("back")
        assertNull(viewModel.uiState.value.confirm)
        // Every tap opens the sheet for the amount on show.
        viewModel.type("2")
        viewModel.onAmountContinue()
        assertEquals(Dash(12_000), viewModel.uiState.value.confirm?.request?.amount)
    }

    // ── the send-time top-up minimum refusal: back to the amount ─────────────

    @Test
    fun theSendTimeTopUpMinimumRefusal_returnsToTheAmountWithBelowMinimum_notANotSentOutcome() {
        // The page thought a lock would be resumed (or could not tell); the send found a new one.
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM)
        val viewModel = coreTopUpViewModel()
        viewModel.type("0.0001")
        viewModel.onAmountContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(1, service.sends.size)

        with(viewModel.uiState.value) {
            assertEquals(ExternalSendStatus.Idle, status)
            assertNull(confirm)
            assertFalse(finished)
            assertEquals(ExternalSendStep.AMOUNT, step)
            assertEquals(CoreTopUpRoute.NEW_LOCK, coreTopUpRoute)
            assertEquals(AmountEntryProblem.BelowMinimum(Dash(CORE_MIN_IDENTITY_TOP_UP_DUFFS)), amountProblem)
            assertFalse(canContinueAmount)
            assertEquals(Dash(10_000), amount)
        }
        assertEquals(ExternalSendExecution.Idle, executor.state.value)
        // Continue stays blocked: nothing else is sent.
        viewModel.onAmountContinue()
        assertNull(viewModel.uiState.value.confirm)
        assertEquals(1, service.sends.size)
    }

    @Test
    fun otherNotSentReasons_keepTheirOutcome() {
        service.topUpRoute = CoreTopUpRoute.RESUMES_LOCK
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.GENERIC)
        val viewModel = coreTopUpViewModel()
        viewModel.type("0.0001")
        viewModel.onAmountContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        assertEquals(
            ExternalSendStatus.Done(ExternalSendResult.NotSent(NotSentReason.GENERIC)),
            viewModel.uiState.value.status
        )
        assertEquals(CoreTopUpRoute.RESUMES_LOCK, viewModel.uiState.value.coreTopUpRoute)
    }

    @Test
    fun theTopUpMinimumRefusal_ofAnotherDestination_isAnOrdinaryNotSentOutcome_neverAcknowledgedSilently() {
        // The refused top-up finished while no screen for its identity was on show.
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM)
        assertTrue(
            executor.submit(
                ExternalSendRequest(SendBalance.CORE, SendDestination.Identity(identityId), Dash(10_000), false, WALLET_A)
            )
        )
        service.ownIdentity = true
        service.balances.getValue(SendBalance.CORE).value = oneDash
        val viewModel = buildViewModel()
        viewModel.goToAmount(otherIdentityId)

        val notSent = ExternalSendResult.NotSent(NotSentReason.BELOW_TOP_UP_MINIMUM)
        assertEquals(ExternalSendStatus.Done(notSent), viewModel.uiState.value.status)
        assertEquals(ExternalSendExecution.Finished(service.sends.single(), notSent), executor.state.value)
        assertNull(viewModel.uiState.value.amountProblem)
        // The existing generic Not sent copy; acknowledged like any other Not sent.
        assertEquals(R.string.external_send_not_sent_generic, notSentMessageFor(NotSentReason.BELOW_TOP_UP_MINIMUM))
        viewModel.onResultAcknowledged()
        assertEquals(ExternalSendExecution.Idle, executor.state.value)
        assertEquals(ExternalSendStatus.Idle, viewModel.uiState.value.status)
    }
}
