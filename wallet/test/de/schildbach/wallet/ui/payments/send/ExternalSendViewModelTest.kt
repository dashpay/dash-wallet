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
import de.schildbach.wallet.service.platform.sdk.Bech32m
import de.schildbach.wallet.service.platform.sdk.CORE_PAYMENT_DUST_LIMIT_DUFFS
import de.schildbach.wallet.service.platform.sdk.CORE_PAYMENT_LEAST_FEE_DUFFS
import de.schildbach.wallet.service.platform.sdk.sendAllFeeReserveDuffs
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
import de.schildbach.wallet.service.platform.sdk.WITHDRAWAL_CORE_FEE_DUFFS
import de.schildbach.wallet.service.platform.sdk.detectSendDestination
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
        /** When set, [estimateFee] suspends on it (a slow fee read). */
        var feeGate: CompletableDeferred<Unit>? = null
        var lastFeeIsMax: Boolean? = null
        override suspend fun estimateFee(source: SendBalance, destinationKind: SendBalance, isMax: Boolean): FeeEstimate? {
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
            coreMaxFee: Dash?,
            confirmedWithdrawalCoreFee: Dash?
        ): ExternalSendResult {
            sends += ExternalSendRequest(
                source,
                destination,
                amount,
                isMax,
                expectedWalletIdHex,
                coreMaxFee,
                confirmedWithdrawalCoreFee
            )
            return sendGate?.await() ?: sendResult
        }

        /** The live withdrawal Core fee rule ([ExternalSendService.withdrawalCoreFee]); null = unknown. */
        var withdrawalFee: Dash? = Dash(WITHDRAWAL_CORE_FEE_DUFFS)
        override suspend fun withdrawalCoreFee(): Dash? = withdrawalFee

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

    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        executor = newExecutor()
    }

    private fun newExecutor() = ExternalSendExecutor(service, marker, CoroutineScope(UnconfinedTestDispatcher()))

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildViewModel(
        savedState: SavedStateHandle = SavedStateHandle(),
        rate: ExchangeRate? = null
    ): ExternalSendViewModel {
        val walletUIConfig = mockk<WalletUIConfig> {
            every { observe(WalletUIConfig.SELECTED_CURRENCY) } returns flowOf("USD")
        }
        val rates = mockk<ExchangeRatesProvider> {
            every { observeExchangeRate(any()) } returns flowOf(rate)
        }
        return ExternalSendViewModel(service, executor, walletUIConfig, rates, savedState, network)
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

    /**
     * The character bound never validates a prefix of a token: a `dash:` invoice URI cut before
     * its `r=` would otherwise read as a plain payment of its amount.
     */
    @Test
    fun clipboard_invoiceUriCutBeforeItsR_isNotOffered() {
        val viewModel = buildViewModel()
        val prefix = "dash:$coreAddress?amount=0.5"
        val invoice = "$prefix&r=https://merchant.example/i/1"
        // Pad so the cut lands right after `amount=0.5`, before `&r=`.
        val padding = " ".repeat(ExternalSendViewModel.MAX_CLIPBOARD_CHARS - prefix.length)
        val clipboard = "$padding$invoice"
        assertTrue(clipboard.length > ExternalSendViewModel.MAX_CLIPBOARD_CHARS)
        // The cut prefix alone WOULD be a valid destination: the bound must not validate it.
        assertTrue(detectSendDestination(prefix, network) is DestinationParse.Valid)
        // The partial token is dropped (with the whitespace run before it).
        assertEquals("", ExternalSendViewModel.boundedClipboardText(clipboard))
        assertEquals("a", ExternalSendViewModel.boundedClipboardText("a${clipboard.substring(1)}"))

        viewModel.onClipboardRead(clipboard)
        assertTrue(viewModel.uiState.value.clipboardEntries.isEmpty())
    }

    @Test
    fun clipboard_cutOnWhitespace_keepsTheWholeLastToken() {
        val viewModel = buildViewModel()
        val uri = "dash:$coreAddress?amount=0.5"
        val padding = " ".repeat(ExternalSendViewModel.MAX_CLIPBOARD_CHARS - uri.length)
        viewModel.onClipboardRead("$padding$uri more")
        assertEquals(listOf(uri), viewModel.uiState.value.clipboardEntries)
    }

    @Test
    fun clipboard_shortUntruncatedUri_isOffered() {
        val viewModel = buildViewModel()
        val uri = "dash:$coreAddress?amount=0.5"
        assertEquals("pay $uri", ExternalSendViewModel.boundedClipboardText("pay $uri"))
        viewModel.onClipboardRead("pay $uri")
        assertEquals(listOf(uri), viewModel.uiState.value.clipboardEntries)
    }

    /** A token too long to be any destination does not hide a real address next to it. */
    @Test
    fun clipboard_withAnOversizedToken_stillOffersTheAddress() {
        val viewModel = buildViewModel()
        viewModel.onClipboardRead("${"2".repeat(4_000)} $shieldedAddress")
        assertEquals(listOf(shieldedAddress), viewModel.uiState.value.clipboardEntries)
    }

    // ── source choice ────────────────────────────────────────────────────────

    @Test
    fun initialSource_isTheFirstSupported_inCoreShieldedPlatformIdentityOrder() {
        val core = buildViewModel().apply { goToAmount(coreAddress) }
        assertEquals(SendBalance.CORE, core.uiState.value.source)

        // Core pays a P2PKH Platform address (fundFromAssetLockExternal) ...
        val platform = buildViewModel().apply { goToAmount(platformAddress) }
        assertEquals(SendBalance.CORE, platform.uiState.value.source)

        // ... but not a P2SH one; Shielded can.
        val p2sh = buildViewModel().apply { goToAmount(platformP2shAddress) }
        assertEquals(SendBalance.SHIELDED, p2sh.uiState.value.source)
    }

    @Test
    fun initialSource_forAnIdentity_isCoreOnlyWhenTheIdentityIsOurOwn() {
        service.hasIdentity.value = true
        service.ownIdentity = false
        val other = buildViewModel().apply { goToAmount(identityId) }
        assertEquals(SendBalance.SHIELDED, other.uiState.value.source)
        // Core tops up only a managed identity; Platform tops up anyone's (platform#5860).
        assertEquals(SendSupport.NEEDS_OWN_IDENTITY, other.uiState.value.supportOf(SendBalance.CORE))
        assertEquals(SendSupport.SUPPORTED, other.uiState.value.supportOf(SendBalance.PLATFORM))
        other.onSourceSelected(SendBalance.CORE)
        assertEquals(SendBalance.SHIELDED, other.uiState.value.source)
        other.onSourceSelected(SendBalance.PLATFORM)
        assertEquals(SendBalance.PLATFORM, other.uiState.value.source)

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
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformP2shAddress)

        viewModel.onSourceSelected(SendBalance.CORE)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)

        // No identity: the Identity row is not listed and cannot be picked.
        assertFalse(SendBalance.IDENTITY in viewModel.uiState.value.sources)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.SHIELDED, viewModel.uiState.value.source)

        viewModel.onSourceSelected(SendBalance.PLATFORM)
        assertEquals(SendBalance.PLATFORM, viewModel.uiState.value.source)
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
        assertEquals(twoDash, viewModel.uiState.value.balance)
        assertEquals(oneDash, viewModel.uiState.value.maxSendable)

        viewModel.onSourceSelected(SendBalance.PLATFORM)
        assertNull(viewModel.uiState.value.balance)
        assertNull(viewModel.uiState.value.maxSendable)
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
        // MO-1121 QA: 0.02039398 on Platform; the withdrawal fee reserve leaves 0.01638708.
        val cap = Dash(1_638_708L)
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
            step = ExternalSendStep.AMOUNT,
            destination = SendDestination.Core(coreAddress),
            source = SendBalance.PLATFORM,
            amountText = "0.01739398",
            balance = Dash(2_039_398L),
            maxSendable = cap
        )
        assertTrue(over.exceedsBalance)
        assertFalse(over.canContinueAmount)
        assertTrue(over.copy(amountText = "0.01638708").canContinueAmount)
        assertFalse(over.copy(amountText = "0.01638709").canContinueAmount)
        // Other pairs keep the balance as the bound while their Max is unknown.
        assertTrue(over.copy(source = SendBalance.SHIELDED, maxSendable = null).canContinueAmount)
    }

    @Test
    fun continue_isBlockedForAnUnsupportedPair() {
        val state = ExternalSendUIState(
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
    fun shieldedToCore_noMax_isNotPolled_forABalanceTooSmallToWithdraw() {
        // A shielded balance whose Max is a real "none" (too small after the pool fee): the
        // version no longer makes the Max unknown, so nothing re-reads it on an unchanged balance.
        service.balances.getValue(SendBalance.SHIELDED).value = Dash(1_000L)
        service.max[SendBalance.SHIELDED] = null
        service.withdrawalFee = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        val reads = service.maxReads
        mainDispatcher.scheduler.advanceTimeBy(3 * ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()
        assertEquals(reads, service.maxReads)
        assertNull(viewModel.uiState.value.maxSendable)
    }

    @Test
    fun retriesUnknownMax_coversEveryPairWhoseMaxCanBeUnknownWithAnUnchangedBalance() {
        assertTrue(retriesUnknownMax(SendBalance.PLATFORM, SendBalance.CORE, oneDash))
        assertTrue(retriesUnknownMax(SendBalance.PLATFORM, SendBalance.IDENTITY, oneDash))
        assertTrue(retriesUnknownMax(SendBalance.CORE, SendBalance.CORE, oneDash))
        // A Shielded Max never depends on the protocol version being readable: its null is real.
        assertFalse(retriesUnknownMax(SendBalance.SHIELDED, SendBalance.CORE, oneDash))
        assertFalse(retriesUnknownMax(SendBalance.SHIELDED, SendBalance.PLATFORM, oneDash))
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
    }

    /**
     * A Shielded Max short by the fee of more notes is not sent and no lower amount is offered
     * (the notes a smaller send selects cannot be priced): the Max is cleared, no sheet opens and
     * nothing is submitted; the user enters a smaller amount.
     */
    @Test
    fun shieldedMax_feeChanged_clearsTheMax_opensNoSheet_andSubmitsNothing() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = oneDash
        service.fee = FeeEstimate(Dash(2_001L), exact = false)
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.MAX_FEE_CHANGED)
        val viewModel = buildViewModel()
        viewModel.goToAmount(platformAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.onMaxClick()
        viewModel.onAmountContinue()
        assertTrue(viewModel.submit(requireNotNull(viewModel.confirmedRequest())))
        val done = viewModel.uiState.value.status as ExternalSendStatus.Done
        assertEquals(R.string.external_send_not_sent_max_fee_changed, resultContentFor(done.result).message)

        viewModel.onResultAcknowledged()
        assertEquals(ExternalSendStatus.Idle, viewModel.uiState.value.status)
        assertNull(viewModel.uiState.value.confirm)
        assertFalse(viewModel.uiState.value.isMax)
        assertEquals(Dash.ZERO, viewModel.uiState.value.amount)
        assertFalse(viewModel.uiState.value.canContinueAmount)
        assertEquals(1, service.sends.size)
    }

    @Test
    fun shieldedMax_feeChanged_onAFreshFormThatIsNotAMax_keepsItsAmount() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = oneDash
        service.fee = FeeEstimate(Dash(2_001L), exact = false)
        service.sendResult = ExternalSendResult.NotSent(NotSentReason.MAX_FEE_CHANGED)
        val first = buildViewModel()
        first.goToAmount(platformAddress)
        first.onSourceSelected(SendBalance.SHIELDED)
        first.onMaxClick()
        first.onAmountContinue()
        assertTrue(first.submit(requireNotNull(first.confirmedRequest())))
        // The screen is reopened (a fresh ViewModel, same app-scoped executor) on another pair.
        val other = buildViewModel()
        other.goToAmount(shieldedAddress)
        other.onSourceSelected(SendBalance.SHIELDED)
        assertTrue(other.uiState.value.status is ExternalSendStatus.Done)
        val before = other.uiState.value.amount
        other.onResultAcknowledged()
        assertNull(other.uiState.value.confirm)
        assertFalse(other.uiState.value.isMax)
        assertEquals(before, other.uiState.value.amount)
        assertEquals(1, service.sends.size)
    }

    @Test
    fun shieldedToCore_aFailedCoreFeeRead_isRetried_withTheMaxKnown_untilTypingTheMaxFitsAt13() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = oneDash
        service.withdrawalFee = null // the version read fails while the Max is read
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.SHIELDED)
        viewModel.type("1")
        assertEquals(oneDash, viewModel.uiState.value.maxSendable)
        assertNull(viewModel.uiState.value.withdrawalCoreFee)
        // Conservative while unknown: typing the Max does not fit.
        assertTrue(viewModel.uiState.value.exceedsBalance)

        // The balance does not change; the retry re-reads the rule (protocol 13).
        service.withdrawalFee = Dash(0L)
        mainDispatcher.scheduler.advanceTimeBy(ExternalSendServiceImpl.BALANCE_POLL_MS + 1)
        mainDispatcher.scheduler.runCurrent()
        assertEquals(Dash(0L), viewModel.uiState.value.withdrawalCoreFee)
        assertEquals(oneDash, viewModel.uiState.value.limit)
        assertFalse(viewModel.uiState.value.exceedsBalance)
        assertTrue(viewModel.uiState.value.canContinueAmount)
    }

    @Test
    fun typedShieldedToCore_isBoundedByTheLiveCoreFeeRule() {
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.SHIELDED] = oneDash
        fun limitAt(fee: Dash?): Dash? {
            service.withdrawalFee = fee
            val viewModel = buildViewModel()
            viewModel.goToAmount(coreAddress)
            viewModel.onSourceSelected(SendBalance.SHIELDED)
            viewModel.type("0.5")
            assertEquals(fee, viewModel.uiState.value.withdrawalCoreFee)
            return viewModel.uiState.value.limit
        }
        // Protocol 13: nothing withdrawn on top, a typed amount equal to the Max fits.
        assertEquals(oneDash, limitAt(Dash(0L)))
        // Protocol 14: Max − 190 fits, Max − 189 does not.
        assertEquals(oneDash - Dash(190L), limitAt(Dash(190L)))
        // Unknown: the conservative v14 figure.
        assertEquals(oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS), limitAt(null))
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
            AdvancedSendViewModel.scanActionFor("dash-key:abc", network, supportsConnect = true, isDashConnect = connect)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = false),
            AdvancedSendViewModel.scanActionFor("dash-key:abc", network, supportsConnect = false, isDashConnect = connect)
        )
        val bip70 = "dash:$coreAddress?r=https://example.com/invoice"
        assertEquals(
            AdvancedScanAction.PaymentRequest(bip70),
            AdvancedSendViewModel.scanActionFor(bip70, network, true, connect)
        )
        val uri = "dash:$coreAddress?amount=1"
        assertEquals(AdvancedScanAction.ExternalSend(uri), AdvancedSendViewModel.scanActionFor(uri, network, true, connect))
        assertEquals(
            AdvancedScanAction.ExternalSend(identityId),
            AdvancedSendViewModel.scanActionFor(identityId, network, true, connect)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = true),
            AdvancedSendViewModel.scanActionFor(mainnetCoreAddress, network, true, connect)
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
                    AdvancedSendViewModel.scanActionFor(input, network, true, connect)
                )
            }
        }
        // Mainnet (dash1…) codes scanned on testnet.
        for (address in listOf(mainnetPlatformAddress, mainnetShieldedAddress)) {
            for (input in listOf(address, "dash:$address?amount=0.5")) {
                assertEquals(
                    input,
                    AdvancedScanAction.Error(wrongNetwork = true),
                    AdvancedSendViewModel.scanActionFor(input, network, true, connect)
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
                AdvancedSendViewModel.scanActionFor(input, network, true, DashConnectUri::isConnectUri)
            )
        }
        assertEquals(
            AdvancedScanAction.ExternalSend(identityId),
            AdvancedSendViewModel.scanActionFor(identityId, network, true, DashConnectUri::isConnectUri)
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
    fun amountLimit_typedShieldedToCore_isMaxMinusTheCoreFee_aMaxIsMaxItself() {
        val typed = ExternalSendUIState(
            step = ExternalSendStep.AMOUNT,
            destination = SendDestination.Core(coreAddress),
            source = SendBalance.SHIELDED,
            amountText = "1",
            balance = Dash.COIN * 2L,
            maxSendable = oneDash
        )
        // The Core fee is withdrawn on top of a typed amount: the Max figure itself does not fit
        // (the rule unknown here: the conservative v14 fee).
        assertEquals(oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS), typed.limit)
        // The live rule: 0 at protocol 13 (Max itself fits), 190 at 14 (Max − 189 does not).
        assertEquals(oneDash, typed.copy(withdrawalCoreFee = Dash(0L)).limit)
        assertFalse(typed.copy(withdrawalCoreFee = Dash(0L)).exceedsBalance)
        assertEquals(oneDash - Dash(190L), typed.copy(withdrawalCoreFee = Dash(190L)).limit)
        assertTrue(typed.copy(withdrawalCoreFee = Dash(190L), amountText = "0.99999811").exceedsBalance)
        assertFalse(typed.copy(withdrawalCoreFee = Dash(190L), amountText = "0.9999981").exceedsBalance)
        assertTrue(typed.exceedsBalance)
        assertFalse(typed.canContinueAmount)
        // A Max withdraws it itself.
        val max = typed.copy(maxAmount = oneDash)
        assertTrue(max.isMax)
        assertEquals(oneDash, max.limit)
        assertFalse(max.exceedsBalance)
        // Other destinations keep Max as the bound.
        val toShielded = typed.copy(destination = SendDestination.Shielded(shieldedAddress))
        assertEquals(oneDash, toShielded.limit)
    }

    @Test
    fun confirm_withdrawalsToCore_payTheRecipientTheAmount_exceptAShieldedMax_whichCarriesTheCoreFee() {
        val toCore = SendDestination.Core(coreAddress)
        // Shielded → Core, not Max: the Core fee is withdrawn on top (and is part of the fee).
        val shieldedSend = ExternalSendConfirm(
            ExternalSendRequest(
                SendBalance.SHIELDED,
                toCore,
                oneDash,
                false,
                WALLET_A,
                withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS)
            ),
            FeeEstimate(Dash(2_191), exact = false, withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS)),
            feeLoading = false
        )
        assertFalse(shieldedSend.coreFeeIncluded)
        assertEquals(oneDash, shieldedSend.recipientAmount)
        assertEquals(oneDash + Dash(2_191), shieldedSend.total)

        // Shielded → Core Max: the Max itself is withdrawn, the recipient gets it minus the Core fee.
        val shieldedMax = shieldedSend.copy(request = shieldedSend.request.copy(isMax = true))
        assertTrue(shieldedMax.coreFeeIncluded)
        assertFalse(shieldedMax.feeIncluded)
        assertEquals(oneDash - Dash(WITHDRAWAL_CORE_FEE_DUFFS), shieldedMax.recipientAmount)
        // What leaves the balance: the Max plus the pool fee (2 191 − 190).
        assertEquals(oneDash + Dash(2_001), shieldedMax.total)

        // Protocol 13: no Core fee is carved out; the recipient receives the whole Max.
        val shieldedMax13 = shieldedMax.copy(
            request = shieldedMax.request.copy(withdrawalCoreFee = Dash(0)),
            fee = FeeEstimate(Dash(2_001), exact = false, withdrawalCoreFee = Dash(0))
        )
        assertEquals(oneDash, shieldedMax13.recipientAmount)
        assertEquals(oneDash + Dash(2_001), shieldedMax13.total)
        // Unknown version (no estimate): no recipient figure, never an assumed one.
        val shieldedMaxUnknown = shieldedMax.copy(request = shieldedMax.request.copy(withdrawalCoreFee = null), fee = null)
        assertNull(shieldedMaxUnknown.recipientAmount)
        assertNull(shieldedMaxUnknown.total)
        // ...and it cannot be confirmed: the send requires the confirmed Core fee rule.
        assertFalse(shieldedMaxUnknown.canConfirm)
        assertTrue(shieldedMax.canConfirm)

        // Platform / Identity → Core: the recipient gets the confirmed amount.
        for (source in listOf(SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            val confirm = ExternalSendConfirm(
                ExternalSendRequest(source, toCore, oneDash, false, WALLET_A),
                null,
                feeLoading = false
            )
            assertFalse(confirm.coreFeeIncluded)
            assertEquals(oneDash, confirm.recipientAmount)
            // The fee is unknown, but the Core fee rule must be recorded before Confirm.
            assertFalse(confirm.canConfirm)
            assertTrue(confirm.copy(request = confirm.request.copy(withdrawalCoreFee = Dash(0))).canConfirm)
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
                assertFalse(pair, c.coreFeeIncluded)
                assertFalse(pair, requireNotNull(c.fee).exact)
                assertEquals(pair, oneDash, c.recipientAmount)
                assertEquals(pair, oneDash + Dash(100_000), c.total)
                // A withdrawal to Core can be confirmed only with its recorded Core fee rule.
                if (destination == core) {
                    assertFalse(pair, c.canConfirm)
                    assertTrue(pair, c.copy(request = c.request.copy(withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS))).canConfirm)
                } else {
                    assertTrue(pair, c.canConfirm)
                }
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

    /**
     * A withdrawal to Core confirmed under protocol 13 (Core fee 0) can pay up to the asset unlock's
     * Core fee less if 14 activates before Drive processes it: the recipient amount is approximate
     * and the sheet says why. At 14 nothing changes.
     */
    @Test
    fun confirm_withdrawalToCoreAtProtocol13_marksThePayoutApproximate_withTheUpgradeNote() {
        val toCore = SendDestination.Core(coreAddress)
        for (source in listOf(SendBalance.SHIELDED, SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            val at13 = ExternalSendConfirm(
                ExternalSendRequest(source, toCore, oneDash, false, WALLET_A, withdrawalCoreFee = Dash(0L)),
                FeeEstimate(Dash(1_000L), exact = false),
                feeLoading = false
            )
            assertTrue("$source", at13.payoutMayDropAtUpgrade)
            assertEquals(
                "$source",
                ConfirmNote.payoutMayDropAtUpgrade(),
                externalConfirmNotes(source, toCore, at13.payoutMayDropAtUpgrade).last()
            )
            val at14 = at13.copy(request = at13.request.copy(withdrawalCoreFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS)))
            assertFalse("$source", at14.payoutMayDropAtUpgrade)
            assertFalse(externalConfirmNotes(source, toCore, at14.payoutMayDropAtUpgrade).contains(ConfirmNote.payoutMayDropAtUpgrade()))
        }
        // Not a withdrawal: never.
        assertFalse(payoutMayDropAtUpgrade(SendBalance.CORE, true, Dash(0L)))
        assertFalse(payoutMayDropAtUpgrade(SendBalance.SHIELDED, false, Dash(0L)))
        // Unknown rule: no claim either way (the request cannot be confirmed then).
        assertFalse(payoutMayDropAtUpgrade(SendBalance.SHIELDED, true, null))
        // The note's figure is the asset unlock's Core fee, from the constant.
        assertEquals(R.string.external_send_upgrade_may_lower_payout, ConfirmNote.payoutMayDropAtUpgrade().text)
        assertEquals("0.0000019", ConfirmNote.payoutMayDropAtUpgrade().formatArg)
    }

    @Test
    fun confirmedWithdrawalCoreFee_prefersTheEstimatesValue_andFallsBackToTheLiveRuleOnlyWithoutOne() = runBlocking {
        val live = Dash(999L)
        val withFee = FeeEstimate(Dash(400_000L), exact = false, withdrawalCoreFee = Dash(0L))
        for (source in listOf(SendBalance.SHIELDED, SendBalance.PLATFORM, SendBalance.IDENTITY)) {
            // The sheet's figure is the recorded one, never a second read.
            assertEquals("$source", Dash(0L), confirmedWithdrawalCoreFee(source, true, withFee) { live })
        }
        // No estimate: Platform / Identity fall back to the live rule; Shielded has none.
        assertEquals(live, confirmedWithdrawalCoreFee(SendBalance.PLATFORM, true, null) { live })
        assertEquals(live, confirmedWithdrawalCoreFee(SendBalance.IDENTITY, true, FeeEstimate(Dash(1), false)) { live })
        assertNull(confirmedWithdrawalCoreFee(SendBalance.SHIELDED, true, null) { live })
        // Not a withdrawal to Core: nothing recorded.
        assertNull(confirmedWithdrawalCoreFee(SendBalance.CORE, true, withFee) { live })
        assertNull(confirmedWithdrawalCoreFee(SendBalance.PLATFORM, false, withFee) { live })
    }

    @Test
    fun confirm_platformToCore_recordsTheEstimatesCoreFee_notASecondLiveRead() {
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.PLATFORM] = oneDash
        // The estimate was computed at 13; a later live read would say 14.
        service.fee = FeeEstimate(Dash(400_500L), exact = false, withdrawalCoreFee = Dash(0L))
        service.withdrawalFee = Dash(WITHDRAWAL_CORE_FEE_DUFFS)
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        viewModel.type("0.5")
        viewModel.onAmountContinue()
        // The send then refuses if the live rule is no longer the one the sheet showed.
        assertEquals(Dash(0L), requireNotNull(viewModel.confirmedRequest()).withdrawalCoreFee)
    }

    /** The request records the Core fee rule it was confirmed under; the send carries it to be checked. */
    @Test
    fun confirm_withdrawalToCore_recordsTheConfirmedCoreFeeRule_andTheSendCarriesIt() {
        // Platform → Core: no fee estimate; the live rule is read for the request.
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.PLATFORM] = oneDash
        service.withdrawalFee = Dash(0) // protocol 13
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        viewModel.type("0.5")
        viewModel.onAmountContinue()
        val request = requireNotNull(viewModel.confirmedRequest())
        assertEquals(Dash(0), request.withdrawalCoreFee)
        assertTrue(viewModel.submit(request))
        assertEquals(Dash(0), service.sends.single().withdrawalCoreFee)
    }

    @Test
    fun confirm_withdrawalToCore_withAnUnknownRule_cannotBeConfirmed() {
        service.balances.getValue(SendBalance.PLATFORM).value = twoDash
        service.max[SendBalance.PLATFORM] = oneDash
        service.withdrawalFee = null
        val viewModel = buildViewModel()
        viewModel.goToAmount(coreAddress)
        viewModel.onSourceSelected(SendBalance.PLATFORM)
        viewModel.type("0.5")
        viewModel.onAmountContinue()
        assertNull(viewModel.confirmedRequest())
        assertTrue(service.sends.isEmpty())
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

    // ── Max follows a source change ──────────────────────────────────────────

    private val coreMax = Dash(3_064_752)
    private val shieldedMax = Dash(1_500_000)

    /** Core and Shielded funded, each with its own Max; [platformAddress] opens on Core. */
    private fun maxOnCore(saved: SavedStateHandle = SavedStateHandle()): ExternalSendViewModel {
        service.balances.getValue(SendBalance.CORE).value = twoDash
        service.balances.getValue(SendBalance.SHIELDED).value = twoDash
        service.max[SendBalance.CORE] = coreMax
        service.max[SendBalance.SHIELDED] = shieldedMax
        val viewModel = buildViewModel(saved)
        viewModel.goToAmount(platformAddress)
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
        viewModel.goToAmount(platformAddress)
        viewModel.onSourceSelected(SendBalance.IDENTITY)
        assertEquals(SendBalance.IDENTITY, viewModel.uiState.value.source)
        viewModel.onMaxClick()
        assertEquals(oneDash, viewModel.uiState.value.amount)

        // The identity goes away: the source falls back to Core, and so does Max.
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
    fun scanAction_keepsEveryInvoiceFormatOnTheBasicPath() {
        val connect = { _: String -> false }
        for (invoice in listOf(
            "pay:?r=https://example.com/invoice",
            "DASH:-ABCDEF",
            "dash:?r=https://example.com/invoice",
            "dash:$shieldedAddress?r=https://example.com/invoice"
        )) {
            assertEquals(invoice, AdvancedScanAction.PaymentRequest(invoice), AdvancedSendViewModel.scanActionFor(invoice, network, true, connect))
        }
        val request = "dash:$shieldedAddress?amount=1"
        assertEquals(AdvancedScanAction.ExternalSend(request), AdvancedSendViewModel.scanActionFor(request, network, true, connect))
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = true),
            AdvancedSendViewModel.scanActionFor("dash:$mainnetCoreAddress", network, true, connect)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = false),
            AdvancedSendViewModel.scanActionFor("bitcoin:abc", network, true, connect)
        )
        assertEquals(
            AdvancedScanAction.Error(wrongNetwork = false),
            AdvancedSendViewModel.scanActionFor("3QJmnh", network, true, connect)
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
}
