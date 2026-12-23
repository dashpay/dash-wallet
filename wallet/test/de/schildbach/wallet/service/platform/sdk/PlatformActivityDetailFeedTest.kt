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

import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import de.schildbach.wallet_test.R
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The detail sheet follows its entry live: settlement, failure, wallet change, ownership. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlatformActivityDetailFeedTest {
    private val walletA = "aa".repeat(32)
    private val walletB = "bb".repeat(32)
    private val idHex = "01".repeat(32)
    private val rowId = shieldedHistoryRowId(0, idHex)

    private fun entry(
        status: ShieldedActivityStatus,
        kindTag: Int = ShieldedActivityKindTag.IDENTITY_CREATE,
        id: String = idHex
    ) = ShieldedActivityEntry(
        id = id,
        direction = ShieldedActivityDirection.OUT,
        timestampMs = 1_000L,
        memo = null,
        kindTag = kindTag,
        accountIndex = 0,
        amountCredits = 2_796_148_800L,
        feeCredits = 203_851_200L,
        status = status
    )

    private fun service(
        feed: kotlinx.coroutines.flow.Flow<ShieldedActivitySnapshot?>,
        ownership: () -> CounterpartyOwnership = { CounterpartyOwnership.OWN }
    ): ShieldedBalanceService = mockk<ShieldedBalanceService>().also {
        every { it.observeShieldedActivityOrNotReady() } returns feed
        coEvery { it.counterpartyOwnership(any(), any()) } answers { ownership() }
        coEvery { it.ownShieldedDefaultAddress(any()) } returns ByteArray(43) { 9 }
        coEvery { it.ownIdentityShieldedAddresses(any()) } returns emptyMap()
    }

    private fun PlatformActivityDetailState.statusRes() = (this as PlatformActivityDetailState.Shown).detail.statusRes

    @Test
    fun pendingFlipsToConfirmedAndFailedInPlace_thenARemovedEntryEndsTheSheet() = runTest {
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(
            ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.PENDING)))
        )
        val states = mutableListOf<PlatformActivityDetailState>()
        val job = launch { platformActivityDetailFeed(service(feed), rowId).collect { states += it } }
        runCurrent()
        assertEquals(R.string.transaction_row_status_pending, states.last().statusRes())

        feed.value = ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.CONFIRMED)))
        runCurrent()
        assertEquals(R.string.transaction_details_status_confirmed, states.last().statusRes())

        // A failed entry stays on screen, saying so.
        feed.value = ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.FAILED)))
        runCurrent()
        assertEquals(R.string.transaction_row_status_failed, states.last().statusRes())

        // The entry is gone.
        feed.value = ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.CONFIRMED, id = "02".repeat(32))))
        runCurrent()
        assertEquals(PlatformActivityDetailState.Unavailable, states.last())
        assertTrue(job.isCompleted) // terminal
        assertEquals(4, states.size)
    }

    @Test
    fun anEntryWithNoRecordedAmount_isRebuiltFromItsNotes() = runTest {
        val cmx = ByteArray(32) { 7 }
        val restored = ShieldedActivityEntry(
            id = "01".repeat(32),
            direction = ShieldedActivityDirection.OUT,
            timestampMs = 0L,
            memo = null,
            kindTag = ShieldedActivityKindTag.SENT,
            accountIndex = 0,
            amountCredits = 0L,
            feeCredits = null,
            status = ShieldedActivityStatus.CONFIRMED,
            noteCmxs = cmx
        )
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(ShieldedActivitySnapshot(walletA, listOf(restored)))
        val svc = service(feed).also {
            coEvery { it.noteValuesByCmx(walletA) } returns
                ShieldedNoteValues(own = emptyMap(), outgoing = mapOf("07".repeat(32) to 3_000_000L))
        }
        val states = mutableListOf<PlatformActivityDetailState>()
        backgroundScope.launch { platformActivityDetailFeed(svc, rowId).collect { states += it } }
        runCurrent()
        val detail = (states.last() as PlatformActivityDetailState.Shown).detail
        assertEquals(3_000L, detail.principalDuffs)
        assertNull(detail.feeDuffs)
    }

    @Test
    fun aSentToTheOwnDefaultShieldedAddress_hasNoSheet_aFailedAddressReadRetries() = runTest {
        val toSelf = entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.SENT)
            .copy(counterparty = ByteArray(43) { 9 })
        val selfStates = mutableListOf<PlatformActivityDetailState>()
        launch {
            platformActivityDetailFeed(
                service(MutableStateFlow(ShieldedActivitySnapshot(walletA, listOf(toSelf)))),
                rowId
            ).collect { selfStates += it }
        }
        runCurrent()
        assertEquals(listOf<PlatformActivityDetailState>(PlatformActivityDetailState.Unavailable), selfStates)

        // A failed own-address read is transient: nothing is shown (never an external
        // send), and the read is retried.
        val toOther = toSelf.copy(counterparty = ByteArray(43) { 4 })
        var failRead = true
        val svc = service(MutableStateFlow(ShieldedActivitySnapshot(walletA, listOf(toOther)))).also {
            coEvery { it.ownShieldedDefaultAddress(walletA) } answers {
                if (failRead) throw ShieldedStoreReadException(IllegalStateException("db closed"))
                ByteArray(43) { 9 }
            }
        }
        val states = mutableListOf<PlatformActivityDetailState>()
        backgroundScope.launch { platformActivityDetailFeed(svc, rowId, readRetryDelayMs = 1_000L).collect { states += it } }
        runCurrent()
        assertTrue(states.isEmpty())
        failRead = false
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(R.string.transaction_details_amount_sent, (states.last() as PlatformActivityDetailState.Shown).detail.titleRes)
    }

    @Test
    fun aMoveBetweenTheOwnShieldedAccounts_showsAsAnInternalTransfer_itsReceivingHalfHasNoSheet() = runTest {
        // MO-1269: Shielded (account 0) → Identity Shielded; the identity account's Received of
        // the same note is the other half.
        val identityAccount = ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE
        val note = ByteArray(32) { 5 }
        val send = entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.SENT)
            .copy(counterparty = ByteArray(43) { 4 }, noteCmxs = note + ByteArray(32) { 6 }, spentNullifiers = ByteArray(32) { 8 })
        val receipt = entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.RECEIVED, id = "02".repeat(32))
            .copy(accountIndex = identityAccount, direction = ShieldedActivityDirection.IN, noteCmxs = note)
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(ShieldedActivitySnapshot(walletA, listOf(send, receipt)))

        val states = mutableListOf<PlatformActivityDetailState>()
        launch { platformActivityDetailFeed(service(feed), rowId).collect { states += it } }
        runCurrent()
        val detail = (states.last() as PlatformActivityDetailState.Shown).detail
        assertEquals(R.string.transaction_row_internal_transfer, detail.titleRes)
        assertEquals(R.string.external_send_balance_name_shielded, detail.fromBalanceRes)
        assertEquals(R.string.username_pay_source_identity_shielded, detail.toBalanceRes)

        val receiptStates = mutableListOf<PlatformActivityDetailState>()
        launch {
            platformActivityDetailFeed(service(feed), shieldedHistoryRowId(identityAccount, "02".repeat(32)))
                .collect { receiptStates += it }
        }
        runCurrent()
        assertEquals(listOf<PlatformActivityDetailState>(PlatformActivityDetailState.Unavailable), receiptStates)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aPendingMoveIntoIdentityShielded_showsAsHistoryDoes_aFailedAddressReadRetries() = runTest {
        val address = ByteArray(43) { 4 }
        val send = entry(ShieldedActivityStatus.PENDING, kindTag = ShieldedActivityKindTag.SENT)
            .copy(counterparty = address, spentNullifiers = ByteArray(32) { 8 }, memo = "savings")
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(ShieldedActivitySnapshot(walletA, listOf(send)))
        var read: () -> Map<Int, ByteArray> = { throw ShieldedStoreReadException(IllegalStateException("busy")) }
        val svc = service(feed).also { coEvery { it.ownIdentityShieldedAddresses(walletA) } answers { read() } }

        val states = mutableListOf<PlatformActivityDetailState>()
        launch { platformActivityDetailFeed(svc, rowId, readRetryDelayMs = 1_000L).collect { states += it } }
        runCurrent()
        assertTrue(states.isEmpty())
        read = { mapOf(ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE to address) }
        advanceTimeBy(1_001L)
        runCurrent()
        val detail = (states.last() as PlatformActivityDetailState.Shown).detail
        assertEquals(R.string.transaction_row_internal_transfer, detail.titleRes)
        assertEquals(R.string.transaction_row_status_pending, detail.statusRes)
        assertEquals(R.string.username_pay_source_identity_shielded, detail.toBalanceRes)
        assertEquals("savings", detail.memo)
        coroutineContext.cancelChildren()
    }

    @Test
    fun aPendingMoveOutOfIdentityShielded_opensItsSheet_beforeItsReceiptIsRecorded() = runTest {
        val identityAccount = ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE
        val own = ByteArray(43) { 4 }
        val send = entry(ShieldedActivityStatus.PENDING, kindTag = ShieldedActivityKindTag.SENT).copy(
            accountIndex = identityAccount,
            counterparty = own,
            noteCmxs = ByteArray(32) { 5 },
            spentNullifiers = ByteArray(32) { 8 }
        )
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(ShieldedActivitySnapshot(walletA, listOf(send)))
        val svc = service(feed).also { coEvery { it.ownShieldedDefaultAddress(walletA) } returns own }

        val states = mutableListOf<PlatformActivityDetailState>()
        val rowId = shieldedHistoryRowId(identityAccount, "01".repeat(32))
        launch { platformActivityDetailFeed(svc, rowId).collect { states += it } }
        runCurrent()
        val detail = (states.last() as PlatformActivityDetailState.Shown).detail
        assertEquals(R.string.transaction_row_internal_transfer, detail.titleRes)
        assertEquals(R.string.transaction_row_status_pending, detail.statusRes)
        coroutineContext.cancelChildren()
    }

    @Test
    fun walletChangeOrNotReadyAfterLoad_endsTheSheet() = runTest {
        for (next in listOf<ShieldedActivitySnapshot?>(
            ShieldedActivitySnapshot(walletB, listOf(entry(ShieldedActivityStatus.CONFIRMED))),
            null
        )) {
            val feed = MutableStateFlow<ShieldedActivitySnapshot?>(
                ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.CONFIRMED)))
            )
            val states = mutableListOf<PlatformActivityDetailState>()
            launch { platformActivityDetailFeed(service(feed), rowId).collect { states += it } }
            runCurrent()
            assertTrue(states.last() is PlatformActivityDetailState.Shown)
            feed.value = next
            runCurrent()
            assertEquals(PlatformActivityDetailState.Unavailable, states.last())
        }
    }

    @Test
    fun waitsForAReadyWallet_thenGivesUp() = runTest {
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(null)
        val states = mutableListOf<PlatformActivityDetailState>()
        launch { platformActivityDetailFeed(service(feed), rowId, readyWaitMs = 1_000L).collect { states += it } }
        runCurrent()
        assertTrue(states.isEmpty()) // not ready yet: nothing shown, nothing fabricated
        advanceTimeBy(1_001L)
        runCurrent()
        assertEquals(listOf<PlatformActivityDetailState>(PlatformActivityDetailState.Unavailable), states)
    }

    @Test
    fun ownershipIsReResolvedPerEmission() = runTest {
        var ownership = CounterpartyOwnership.OWN
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(
            ShieldedActivitySnapshot(
                walletA,
                listOf(entry(ShieldedActivityStatus.PENDING, kindTag = ShieldedActivityKindTag.UNSHIELD))
            )
        )
        val states = mutableListOf<PlatformActivityDetailState>()
        backgroundScope.launch { platformActivityDetailFeed(service(feed) { ownership }, rowId).collect { states += it } }
        runCurrent()
        assertEquals(
            R.string.external_send_balance_name_platform,
            (states.last() as PlatformActivityDetailState.Shown).detail.toBalanceRes
        )
        ownership = CounterpartyOwnership.EXTERNAL
        feed.value = ShieldedActivitySnapshot(
            walletA,
            listOf(entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.UNSHIELD))
        )
        runCurrent()
        val detail = (states.last() as PlatformActivityDetailState.Shown).detail
        assertEquals(null, detail.toBalanceRes)
        assertEquals(R.string.transaction_details_amount_sent, detail.titleRes)
    }

    @Test
    fun anOwnWithdrawalPaidOnCore_closesTheSheetOnTheL1Refresh() = runTest {
        // Pre-review finding 4: the payout lands on Core and changes no shielded entry; the
        // history row goes on the L1 re-plan, so the open sheet must not stay "Pending".
        var ownership = CounterpartyOwnership.OWN
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(
            ShieldedActivitySnapshot(
                walletA,
                listOf(entry(ShieldedActivityStatus.PENDING, kindTag = ShieldedActivityKindTag.WITHDRAWAL))
            )
        )
        val l1Writes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val states = mutableListOf<PlatformActivityDetailState>()
        val job = launch {
            platformActivityDetailFeed(
                service(feed) { ownership },
                rowId,
                refreshSignals = l1Writes,
                refreshDebounceMs = 2_000L
            ).collect { states += it }
        }
        runCurrent()
        assertEquals(R.string.transaction_row_status_pending, states.last().statusRes())

        // The payout is written to the L1 display cache: no activity emission at all.
        ownership = CounterpartyOwnership.OWN_PAID_ON_CORE
        l1Writes.tryEmit(Unit)
        runCurrent()
        assertEquals(1, states.size) // debounced, like the history re-plan
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(PlatformActivityDetailState.Unavailable, states.last())
        assertTrue(job.isCompleted) // terminal: the sheet closes
    }

    @Test
    fun malformedRowIdUnknownWithdrawalOrAFailingFeed_areUnavailable() = runTest {
        val ok = MutableStateFlow<ShieldedActivitySnapshot?>(
            ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.CONFIRMED)))
        )
        val collect = { svc: ShieldedBalanceService, id: String ->
            val out = mutableListOf<PlatformActivityDetailState>()
            launch { platformActivityDetailFeed(svc, id).collect { out += it } }
            out
        }
        val malformed = collect(service(ok), "shielded:0:nothex")
        val withdrawal = collect(
            service(
                MutableStateFlow(
                    ShieldedActivitySnapshot(
                        walletA,
                        listOf(entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.WITHDRAWAL))
                    )
                )
            ) { CounterpartyOwnership.UNKNOWN },
            rowId
        )
        val failing = collect(service(flow { throw IllegalStateException("db closed") }), rowId)
        runCurrent()
        assertEquals(listOf<PlatformActivityDetailState>(PlatformActivityDetailState.Unavailable), malformed)
        assertEquals(listOf<PlatformActivityDetailState>(PlatformActivityDetailState.Unavailable), withdrawal)
        assertEquals(listOf<PlatformActivityDetailState>(PlatformActivityDetailState.Unavailable), failing)
    }

    @Test
    fun aFailedStoreRead_keepsTheShownDetail_andRetries() = runTest {
        var failNext = false
        val feed = MutableStateFlow<ShieldedActivitySnapshot?>(
            ShieldedActivitySnapshot(
                walletA,
                listOf(entry(ShieldedActivityStatus.PENDING, kindTag = ShieldedActivityKindTag.UNSHIELD))
            )
        )
        val svc = mockk<ShieldedBalanceService>().also {
            every { it.observeShieldedActivityOrNotReady() } returns feed
            coEvery { it.counterpartyOwnership(any(), any()) } answers {
                if (failNext) {
                    failNext = false
                    throw ShieldedStoreReadException(IllegalStateException("db locked"))
                }
                CounterpartyOwnership.OWN
            }
        }
        val states = mutableListOf<PlatformActivityDetailState>()
        backgroundScope.launch {
            platformActivityDetailFeed(svc, rowId, readRetryDelayMs = 5_000L).collect { states += it }
        }
        runCurrent()
        assertEquals(R.string.transaction_row_status_pending, states.last().statusRes())

        // The entry confirms, but this emission's ownership read fails: nothing is
        // emitted (the pending detail stays shown), never "unavailable".
        failNext = true
        feed.value = ShieldedActivitySnapshot(
            walletA,
            listOf(entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.UNSHIELD))
        )
        runCurrent()
        assertEquals(1, states.size)
        assertTrue(states.none { it is PlatformActivityDetailState.Unavailable })

        // After the pause the feed re-reads and shows the confirmed entry.
        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals(R.string.transaction_details_status_confirmed, states.last().statusRes())
        assertTrue(states.none { it is PlatformActivityDetailState.Unavailable })
    }

    // ── The recipient of a private payment to a username (MO-1248) ──────

    private val tipAddress = ByteArray(43) { 4 }
    private val bob = ShieldedTipRecipient("04".repeat(43), "BobIdentityBase58", "bob", "Bob B", 500L)

    private fun sentToBob() = entry(ShieldedActivityStatus.CONFIRMED, kindTag = ShieldedActivityKindTag.SENT)
        .copy(counterparty = tipAddress)

    private fun List<PlatformActivityDetailState>.lastDetail() = (last() as PlatformActivityDetailState.Shown).detail

    @Test
    fun aSentWithARecordedRecipient_carriesThem_asHistoryNamesIt() = runTest {
        val run = mutableListOf<PlatformActivityDetailState>()
        val svc = service(MutableStateFlow(ShieldedActivitySnapshot(walletA, listOf(sentToBob())))) {
            CounterpartyOwnership.UNKNOWN
        }
        backgroundScope.launch {
            platformActivityDetailFeed(svc, rowId, tipRecipients = { listOf(bob) }).collect { run += it }
        }
        runCurrent()
        assertEquals(bob, run.lastDetail().toRecipient)
        // The address it was paid at is still carried, for its own row.
        assertTrue(run.lastDetail().toAddress != null)
    }

    @Test
    fun aFailedRecipientRead_showsTheEntryUnnamed_neverAGuess() = runTest {
        val run = mutableListOf<PlatformActivityDetailState>()
        val svc = service(MutableStateFlow(ShieldedActivitySnapshot(walletA, listOf(sentToBob())))) {
            CounterpartyOwnership.UNKNOWN
        }
        backgroundScope.launch {
            platformActivityDetailFeed(
                svc,
                rowId,
                tipRecipients = { throw IllegalStateException("db closed") }
            ).collect { run += it }
        }
        runCurrent()
        assertNull(run.lastDetail().toRecipient)
        assertTrue(run.lastDetail().toAddress != null)
    }

    @Test
    fun aRecordForAnotherAddress_orAnEntryThatIsNoSend_namesNothing_andIsNotRead() = runTest {
        var reads = 0
        val records: suspend () -> List<ShieldedTipRecipient> = { reads++; listOf(bob.copy(addressHex = "05".repeat(43))) }
        val run = mutableListOf<PlatformActivityDetailState>()
        val svc = service(MutableStateFlow(ShieldedActivitySnapshot(walletA, listOf(sentToBob())))) {
            CounterpartyOwnership.UNKNOWN
        }
        backgroundScope.launch { platformActivityDetailFeed(svc, rowId, tipRecipients = records).collect { run += it } }
        runCurrent()
        assertNull(run.lastDetail().toRecipient)
        assertEquals(1, reads)

        // Not a Sent (an identity create): the record is never read.
        val other = mutableListOf<PlatformActivityDetailState>()
        val svc2 = service(MutableStateFlow(ShieldedActivitySnapshot(walletA, listOf(entry(ShieldedActivityStatus.CONFIRMED)))))
        backgroundScope.launch { platformActivityDetailFeed(svc2, rowId, tipRecipients = records).collect { other += it } }
        runCurrent()
        assertNull(other.lastDetail().toRecipient)
        assertEquals(1, reads)
    }
}
