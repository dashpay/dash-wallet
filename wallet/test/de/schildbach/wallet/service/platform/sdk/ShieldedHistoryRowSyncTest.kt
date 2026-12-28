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

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import de.schildbach.wallet.database.AppDatabase
import de.schildbach.wallet.database.dao.TxDisplayCacheDao
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.DisplayCacheRefreshBus
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The shielded-row writer against the REAL `tx_display_cache` schema (schema 23):
 * the not-ready / empty distinction, the L1-row isolation in both directions, and
 * the post-wipe hold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [29], manifest = Config.NONE)
class ShieldedHistoryRowSyncTest {
    private lateinit var db: AppDatabase
    private lateinit var dao: TxDisplayCacheDao
    private lateinit var scope: CoroutineScope
    private val activity = MutableStateFlow<ShieldedActivitySnapshot?>(null)
    private val walletA = "aa".repeat(32)
    private val walletB = "bb".repeat(32)
    private val l1Txid = "cd".repeat(32)
    @Volatile
    private var ownership = CounterpartyOwnership.OWN
    private val bus = DisplayCacheRefreshBus()

    /** The own shield locks' note values ([ShieldedBalanceService.ownShieldLockNoteCredits]); may throw. */
    @Volatile
    private var lockCredits: () -> List<Long> = { emptyList() }

    /** The notes' tree positions by cmx hex ([ShieldedBalanceService.notePositionsByCmx]); may throw. */
    @Volatile
    private var positions: () -> Map<String, Long> = { emptyMap() }

    /** The note values by cmx hex ([ShieldedBalanceService.noteValuesByCmx]); may throw. */
    @Volatile
    private var noteValues: () -> ShieldedNoteValues = { ShieldedNoteValues.EMPTY }

    /** The wallet's raw default Orchard address ([ShieldedBalanceService.ownShieldedDefaultAddress]); may throw. */
    @Volatile
    private var ownAddress: () -> ByteArray? = { ByteArray(43) { 9 } }

    /** The identity accounts' raw addresses ([ShieldedBalanceService.ownIdentityShieldedAddresses]); may throw. */
    @Volatile
    private var identityAddresses: () -> Map<Int, ByteArray> = { error("read without a candidate send") }

    /** The current rate of the selected currency ([ShieldedHistoryRowSync.readCurrentRate]); may throw. */
    @Volatile
    private var currentRate: () -> TxStoredRate? = { null }

    /** Whether a current rate is loaded (the re-plan trigger). */
    private val rateAvailable = MutableStateFlow(false)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.txDisplayCacheDao()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private fun sync(): ShieldedHistoryRowSync {
        val service = mockk<ShieldedBalanceService>()
        service.delegateOwnershipsPerEntry()
        every { service.observeShieldedActivityOrNotReady() } returns activity
        coEvery { service.counterpartyOwnership(any(), any()) } answers { ownership }
        coEvery { service.ownShieldLockNoteCredits(any()) } answers { lockCredits() }
        coEvery { service.notePositionsByCmx(any()) } answers { positions() }
        coEvery { service.noteValuesByCmx(any()) } answers { noteValues() }
        coEvery { service.ownShieldedDefaultAddress(any()) } answers { ownAddress() }
        coEvery { service.ownIdentityShieldedAddresses(any()) } answers { identityAddresses() }
        return ShieldedHistoryRowSync(
            service, dao, bus, { "res:$it" }, scope, Dispatchers.IO, retryDelayMs = 10L, replanDebounceMs = 10L,
            readCurrentRate = { currentRate() },
            rateAvailability = rateAvailable
        )
    }

    private fun entry(
        id: String,
        kindTag: Int = ShieldedActivityKindTag.IDENTITY_CREATE,
        status: ShieldedActivityStatus = ShieldedActivityStatus.CONFIRMED,
        timestampMs: Long = 1_000L
    ) = ShieldedActivityEntry(
        id = id,
        direction = ShieldedActivityDirection.OUT,
        timestampMs = timestampMs,
        memo = null,
        kindTag = kindTag,
        accountIndex = 0,
        amountCredits = 2_796_148_800L,
        feeCredits = 203_851_200L,
        status = status
    )

    private fun l1Row(rowId: String) = TxDisplayCacheEntry(
        rowId = rowId,
        title = "Received",
        valueSatoshis = 100L,
        iconType = TxDisplayCacheEntry.ICON_RECEIVED,
        iconBgType = TxDisplayCacheEntry.BG_RECEIVED,
        statusText = "",
        comment = "",
        transactionAmount = 1,
        time = 500L,
        hasErrors = false,
        service = null,
        exchangeRateFiatCode = null,
        exchangeRateFiatValue = null,
        contactUsername = null,
        contactDisplayName = null,
        contactAvatarUrl = null,
        contactUserId = null
    )

    private suspend fun ids() = dao.getAll().map { it.rowId }.toSet()

    @Test
    fun notReady_doesNotDelete_realEmptyListDeletesShieldedRowsOnly() = runBlocking {
        val sync = sync()
        dao.insertAll(listOf(l1Row(l1Txid)))
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry("01".repeat(32))))))
        assertEquals(setOf(l1Txid, "shielded:0:${"01".repeat(32)}"), ids())

        // An identical snapshot is a no-op: the stored set already matches.
        assertFalse(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry("01".repeat(32))))))
        assertEquals(setOf(l1Txid, "shielded:0:${"01".repeat(32)}"), ids())

        // Not ready (unknown) is not empty: nothing changes.
        assertFalse(sync.applySnapshot(null))
        assertEquals(setOf(l1Txid, "shielded:0:${"01".repeat(32)}"), ids())

        // A READY wallet's real empty list removes the shielded rows, never the L1 row.
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, emptyList())))
        assertEquals(setOf(l1Txid), ids())
    }

    @Test
    fun statusChangesReplanInPlace_failedStays_aRemovedEntryIsDeleted() = runBlocking {
        val sync = sync()
        val a = "01".repeat(32)
        val b = "02".repeat(32)
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(entry(a, status = ShieldedActivityStatus.PENDING), entry(b)))
        )
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_pending}",
            dao.getEntriesByIds(listOf("shielded:0:$a")).single().statusText)

        // a confirmed, b failed: both rows stay, updated in place.
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(entry(a), entry(b, status = ShieldedActivityStatus.FAILED)))
        )
        val confirmed = dao.getEntriesByIds(listOf("shielded:0:$a")).single()
        assertEquals("", confirmed.statusText)
        // The principal only, never principal + fee.
        assertEquals(-2_796_148L, confirmed.valueSatoshis)
        val failed = dao.getEntriesByIds(listOf("shielded:0:$b")).single()
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_failed}", failed.statusText)
        assertTrue(failed.hasErrors)

        // b is gone from the feed: its row is deleted.
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a))))
        assertEquals(listOf("shielded:0:$a"), dao.getAll().map { it.rowId })
    }

    @Test
    fun aStoredOwnAccountMove_withTheOldRoute_takesItsTwoSidedRouteOnTheNextPass() = runBlocking {
        val identityAccount = ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE
        val address = ByteArray(43) { 4 }
        identityAddresses = { mapOf(identityAccount to address) }
        val move = entry("07".repeat(32), kindTag = ShieldedActivityKindTag.SENT)
            .copy(counterparty = address, spentNullifiers = ByteArray(32) { 8 })
        val snapshot = ShieldedActivitySnapshot(walletA, listOf(move))
        sync().applySnapshot(snapshot)
        val route = "res:${de.schildbach.wallet_test.R.string.transaction_route_shielded_to_identity_shielded}"
        val planned = dao.getAll().single()
        assertEquals(route, planned.routeLabel)

        // As an earlier version of the app stored it.
        dao.insertAll(listOf(planned.copy(routeLabel = "Shielded")))
        assertTrue(sync().applySnapshot(snapshot))
        assertEquals(route, dao.getAll().single().routeLabel)
    }

    @Test
    fun externalUnshield_routesToTheShortenedRecipient_ownIsSignless() = runBlocking {
        val sync = sync()
        val u = "06".repeat(32)
        val platformAddress = byteArrayOf(0) + ByteArray(20) { (it + 1).toByte() }
        val unshield = entry(u, kindTag = ShieldedActivityKindTag.UNSHIELD).copy(counterparty = platformAddress)
        ownership = CounterpartyOwnership.EXTERNAL
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(unshield)))
        val external = dao.getAll().single()
        val full = counterpartyDisplayAddress(unshield, de.schildbach.wallet.Constants.NETWORK_PARAMETERS)!!
        assertEquals(shortenForRow(full), external.routeLabel)
        assertFalse(external.signless)

        ownership = CounterpartyOwnership.OWN
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(unshield)))
        val own = dao.getAll().single()
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_route_shielded_to_platform}", own.routeLabel)
        assertTrue(own.signless)
        assertEquals(-2_796_148L, own.valueSatoshis)
    }

    @Test
    fun anEntryWithNoRecordedAmount_takesItsNoteValues_aFailedNoteReadKeepsTheRows() = runBlocking {
        val sync = sync()
        val keep = "01".repeat(32)
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(keep))))
        val cmx = ByteArray(32) { 7 }
        val restored = entry("09".repeat(32), kindTag = ShieldedActivityKindTag.SENT)
            .copy(amountCredits = 0L, feeCredits = null, noteCmxs = cmx)

        // The note read fails: nothing of the pass is written.
        noteValues = { throw ShieldedStoreReadException(IllegalStateException("db closed")) }
        try {
            sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(keep), restored)))
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
        assertEquals(setOf("shielded:0:$keep"), ids())

        noteValues = { ShieldedNoteValues(own = emptyMap(), outgoing = mapOf("07".repeat(32) to 1_500_000L)) }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(keep), restored)))
        assertEquals(-1_500L, dao.getEntriesByIds(listOf("shielded:0:${"09".repeat(32)}")).single().valueSatoshis)
    }

    @Test
    fun aSentToTheOwnDefaultShieldedAddress_hasNoRow_aFailedAddressReadKeepsTheRows() = runBlocking {
        val sync = sync()
        val keep = "01".repeat(32)
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(keep))))
        val toSelf = entry("03".repeat(32), kindTag = ShieldedActivityKindTag.SENT).copy(counterparty = ByteArray(43) { 9 })
        val toOther = entry("04".repeat(32), kindTag = ShieldedActivityKindTag.SENT).copy(counterparty = ByteArray(43) { 4 })
        val snapshot = ShieldedActivitySnapshot(walletA, listOf(entry(keep), toSelf, toOther))

        // The own-address read fails (or the address is unbound): nothing of the pass is
        // written, so a send to self never renders as external.
        ownAddress = { throw ShieldedStoreReadException(IllegalStateException("db closed")) }
        try {
            sync.applySnapshot(snapshot)
            fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
        assertEquals(setOf("shielded:0:$keep"), ids())

        ownAddress = { ByteArray(43) { 9 } }
        sync.applySnapshot(snapshot)
        assertEquals(setOf("shielded:0:$keep", "shielded:0:${"04".repeat(32)}"), ids())
    }

    @Test
    fun aFailedMoveIntoIdentityShielded_isAnInternalTransfer_unreadableAddressesKeepTheRows() = runBlocking {
        val sync = sync()
        val address = ByteArray(43) { 4 }
        val send = entry("01".repeat(32), kindTag = ShieldedActivityKindTag.SENT, status = ShieldedActivityStatus.FAILED)
            .copy(counterparty = address, spentNullifiers = ByteArray(32) { 8 })
        val other = entry("02".repeat(32))
        suspend fun title() = dao.getEntriesByIds(listOf("shielded:0:${"01".repeat(32)}")).single().title
        val sent = "res:${de.schildbach.wallet_test.R.string.transaction_row_status_sent}"
        val internal = "res:${de.schildbach.wallet_test.R.string.transaction_row_internal_transfer}"

        // No send that may be one: not read (it would throw).
        val noCandidate = send.copy(spentNullifiers = ByteArray(0))
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(other, noCandidate))))
        assertEquals(sent, title())

        // No identity account: the pass goes through, a new entry is written.
        identityAddresses = { emptyMap() }
        val third = entry("03".repeat(32))
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(other, send, third))))
        assertEquals(sent, title())
        assertEquals(3, dao.getAll().size)

        identityAddresses = { mapOf(ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE + 3 to address) }
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(other, send, third))))
        assertEquals(internal, title())

        // A failed read writes nothing: the row stays the move it is.
        identityAddresses = { throw ShieldedStoreReadException(IllegalStateException("busy")) }
        val failure = runCatching { sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(send))) }.exceptionOrNull()
        assertTrue("$failure", failure is ShieldedStoreReadException)
        assertEquals(internal, title())
        assertEquals(3, dao.getAll().size)

        // The running sync retries by itself, with no new activity, until they are readable.
        val reads = java.util.concurrent.atomic.AtomicInteger()
        identityAddresses = {
            if (reads.incrementAndGet() < 3) throw ShieldedStoreReadException(IllegalStateException("unbound"))
            mapOf(ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE to address)
        }
        activity.value = ShieldedActivitySnapshot(walletA, listOf(send))
        sync.start()
        awaitIds(setOf("shielded:0:${"01".repeat(32)}"))
        assertTrue("${reads.get()}", reads.get() >= 3)
        assertEquals(internal, title())
    }

    @Test
    fun l1Writers_neverDeleteOrCountShieldedRows() = runBlocking {
        val sync = sync()
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry("01".repeat(32)))))
        dao.insertAll(listOf(l1Row(l1Txid)))
        assertEquals(1, dao.getCount())
        assertEquals(500L, dao.oldestTimeMs())

        // The dashj rebuild's replaceAll and the L1-only clear keep the shielded row.
        dao.replaceAll(listOf(l1Row("ef".repeat(32))))
        assertEquals(setOf("ef".repeat(32), "shielded:0:${"01".repeat(32)}"), ids())
        dao.deleteAllL1()
        assertEquals(setOf("shielded:0:${"01".repeat(32)}"), ids())
        assertEquals(0, dao.getCount())

        // The wipe's deleteAll clears everything.
        dao.deleteAll()
        assertEquals(emptySet<String>(), ids())
    }

    @Test
    fun transactionalL1Helpers_keepShieldedRows_andOnlyTheWipeClearsThem() = runBlocking {
        val sync = sync()
        val shieldedId = "shielded:0:${"01".repeat(32)}"
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry("01".repeat(32)))))
        dao.insertAll(listOf(l1Row(l1Txid)))

        // The dashj rebuild and the rescan clear replace the L1 rows only.
        dao.replaceAllWithMemberships(listOf(l1Row("ef".repeat(32))), emptyList())
        assertEquals(setOf("ef".repeat(32), shieldedId), ids())
        dao.replaceAllWithMemberships(emptyList(), emptyList())
        assertEquals(setOf(shieldedId), ids())

        // With only a shielded row the L1 history counts as empty, and the one-time
        // seed from dashj still writes its rows beside it.
        assertEquals(0, dao.getCount())
        assertEquals(null, dao.oldestTimeMs())
        dao.seedMissing(listOf(l1Row(l1Txid)), emptyList())
        assertEquals(setOf(l1Txid, shieldedId), ids())
        assertEquals(1, dao.getCount())

        // The wallet wipe clears every row.
        dao.clearAllWithMemberships()
        assertEquals(emptySet<String>(), ids())
    }

    @Test(expected = IllegalArgumentException::class)
    fun replaceShieldedRows_refusesAnL1Row() = runBlocking {
        dao.replaceShieldedRows(listOf(l1Row(l1Txid)), null, null)
        Unit
    }

    @Test
    fun replaceShieldedRows_handlesMoreRowsThanSqliteBindsInOneStatement() = runBlocking {
        val sync = sync()
        val many = (0 until 1_200).map { entry("%064x".format(it)) }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, many))
        assertEquals(1_200, dao.getAll().size)
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, many.take(3)))
        assertEquals(3, dao.getAll().size)
    }

    @Test
    fun collector_writesLiveEmissions_andTheWipeHoldsTheWipedWalletOff() = runBlocking {
        val sync = sync()
        sync.start()
        sync.start() // idempotent
        val a = "01".repeat(32)
        activity.value = ShieldedActivitySnapshot(walletA, listOf(entry(a)))
        awaitIds(setOf("shielded:0:$a"))

        sync.stopForWalletWipe()
        dao.deleteAll() // the wipe's clearDatabase
        // While fenced, emissions are not collected at all.
        activity.value = ShieldedActivitySnapshot(walletA, listOf(entry(a), entry("02".repeat(32))))
        sync.start() // a start during the wipe is refused
        sync.resumeAfterWalletWipe()
        // The shielded service still reports the wiped wallet as ready: held off.
        repeat(20) { yield() }
        Thread.sleep(100)
        assertEquals(emptySet<String>(), ids())

        // Another wallet becomes ready: its rows are written.
        val c = "03".repeat(32)
        activity.value = ShieldedActivitySnapshot(walletB, listOf(entry(c)))
        awaitIds(setOf("shielded:0:$c"))
    }

    @Test
    fun wipeHold_releasedByNotReady_soASameSeedRestoreShowsItsRows() = runBlocking {
        val sync = sync()
        val a = "01".repeat(32)
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a))))
        sync.stopForWalletWipe()
        dao.deleteAll()
        sync.resumeAfterWalletWipe()
        assertFalse(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a)))))
        assertFalse(sync.applySnapshot(null)) // runtime torn down
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a)))))
        assertEquals(setOf("shielded:0:$a"), ids())
    }

    private suspend fun rateOf(rowId: String): Pair<String?, Long?> =
        dao.getEntriesByIds(listOf(rowId)).single().let { it.exchangeRateFiatCode to it.exchangeRateFiatValue }

    @Test
    fun rate_nullUntilARateLoads_thenStamped_andNeverReplacedByLaterRatesOrReplans() = runBlocking {
        val sync = sync()
        val a = "01".repeat(32)
        val rowId = "shielded:0:$a"
        // No rate loaded: the row is written without one (none invented).
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a, status = ShieldedActivityStatus.PENDING)))))
        assertEquals(null to null, rateOf(rowId))

        // A rate is loaded: the next pass fills it, the row otherwise unchanged.
        currentRate = { TxStoredRate("USD", 3_241_670_000L) }
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a, status = ShieldedActivityStatus.PENDING)))))
        assertEquals("USD" to 3_241_670_000L, rateOf(rowId))

        // A newer quote, a currency change and a re-plan that changes the row
        // (pending -> confirmed) all keep the first rate.
        currentRate = { TxStoredRate("EUR", 2_900_000_000L) }
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a)))))
        assertEquals("USD" to 3_241_670_000L, rateOf(rowId))
        assertEquals("", dao.getEntriesByIds(listOf(rowId)).single().statusText)

        // An unchanged plan under a new quote writes nothing.
        currentRate = { TxStoredRate("USD", 4_000_000_000L) }
        assertFalse(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a)))))
        assertEquals("USD" to 3_241_670_000L, rateOf(rowId))
    }

    @Test
    fun rate_stampedOnFirstWrite_includingAnUndatedEntry() = runBlocking {
        currentRate = { TxStoredRate("USD", 3_241_670_000L) }
        val sync = sync()
        val dated = "01".repeat(32)
        val undated = "02".repeat(32)
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(entry(dated), entry(undated, timestampMs = 0L)))
        )
        assertEquals("USD" to 3_241_670_000L, rateOf("shielded:0:$dated"))
        assertEquals("USD" to 3_241_670_000L, rateOf("shielded:0:$undated"))
        assertTrue(dao.getEntriesByIds(listOf("shielded:0:$undated")).single().time < 0)
    }

    @Test
    fun failedRateRead_stillWritesTheRows_withoutARate_andKeepsAStoredRate() = runBlocking {
        val sync = sync()
        val a = "01".repeat(32)
        val b = "02".repeat(32)
        currentRate = { TxStoredRate("USD", 3_241_670_000L) }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a))))

        currentRate = { throw IllegalStateException("rates db locked") }
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a), entry(b)))))
        assertEquals(setOf("shielded:0:$a", "shielded:0:$b"), ids())
        assertEquals("USD" to 3_241_670_000L, rateOf("shielded:0:$a"))
        assertEquals(null to null, rateOf("shielded:0:$b"))
    }

    @Test
    fun wipe_clearsRatedRows_andARewrittenRowTakesTheRateOfItsNewFirstWrite() = runBlocking {
        val sync = sync()
        val a = "01".repeat(32)
        currentRate = { TxStoredRate("USD", 3_241_670_000L) }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a))))
        dao.clearAllWithMemberships()
        assertEquals(emptySet<String>(), ids())

        currentRate = { TxStoredRate("EUR", 2_900_000_000L) }
        assertTrue(sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(entry(a)))))
        assertEquals("EUR" to 2_900_000_000L, rateOf("shielded:0:$a"))
    }

    @Test
    fun collector_aRateBecomingAvailable_fillsUnratedRows() = runBlocking {
        val sync = sync()
        sync.start()
        val a = "01".repeat(32)
        activity.value = ShieldedActivitySnapshot(walletA, listOf(entry(a)))
        awaitIds(setOf("shielded:0:$a"))
        assertEquals(null to null, rateOf("shielded:0:$a"))

        // Nothing else changes: only the availability trigger can re-plan.
        currentRate = { TxStoredRate("USD", 3_241_670_000L) }
        rateAvailable.value = true
        withTimeout(5_000) {
            while (rateOf("shielded:0:$a") != ("USD" to 3_241_670_000L)) kotlinx.coroutines.delay(10)
        }
    }

    private suspend fun awaitIds(expected: Set<String>) {
        withTimeout(5_000) {
            while (ids() != expected) kotlinx.coroutines.delay(10)
        }
    }

    @Test
    fun ownershipIsResolvedAgainstTheSnapshotsWallet_foreignWithdrawalGetsASentRow() = runBlocking {
        val service = mockk<ShieldedBalanceService>()
        service.delegateOwnershipsPerEntry()
        every { service.observeShieldedActivityOrNotReady() } returns activity
        coEvery { service.counterpartyOwnership(walletA, any()) } returns CounterpartyOwnership.EXTERNAL
        val sync = ShieldedHistoryRowSync(
            service, dao, DisplayCacheRefreshBus(), { "res:$it" }, scope, Dispatchers.IO, retryDelayMs = 10L
        )
        val w = "05".repeat(32)
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(entry(w, kindTag = ShieldedActivityKindTag.WITHDRAWAL)))
        )
        val row = dao.getAll().single()
        assertEquals("shielded:0:$w", row.rowId)
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_sent}", row.title)
        // A withdrawal shows its recorded gross (the amount withdrawn).
        assertEquals(-2_796_148L, row.valueSatoshis)
        coVerify { service.counterpartyOwnership(walletA, any()) }
    }

    @Test
    fun unknownWithdrawalDestination_getsNoRow() = runBlocking {
        ownership = CounterpartyOwnership.UNKNOWN
        val sync = sync()
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(entry("05".repeat(32), kindTag = ShieldedActivityKindTag.WITHDRAWAL)))
        )
        assertEquals(emptySet<String>(), ids())
    }

    @Test
    fun ownWithdrawal_unshieldedUntilPaidOnCore_thenAnL1WriteReplansItAway() = runBlocking {
        val w = "05".repeat(32)
        val sync = sync()
        sync.start()
        // In Platform's withdrawal queue: no Core output yet → an own, pending
        // "Internal Transfer" (signless).
        activity.value = ShieldedActivitySnapshot(walletA, listOf(entry(w, kindTag = ShieldedActivityKindTag.WITHDRAWAL)))
        awaitIds(setOf("shielded:0:$w"))
        val row = dao.getAll().single()
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_internal_transfer}", row.title)
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_pending}", row.statusText)
        assertTrue(row.signless)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        // A withdrawal shows its recorded gross (the amount withdrawn).
        assertEquals(-2_796_148L, row.valueSatoshis)

        // The payout lands on Core (txo held) and the L1 writer inserts its row and
        // signals the bus — no shielded_activities change at all.
        ownership = CounterpartyOwnership.OWN_PAID_ON_CORE
        dao.insertAll(listOf(l1Row(l1Txid)))
        bus.signalChanged()
        awaitIds(setOf(l1Txid))
    }

    @Test
    fun ownWithdrawalAlreadyPaidOnCore_getsNoRow() = runBlocking {
        ownership = CounterpartyOwnership.OWN_PAID_ON_CORE
        val sync = sync()
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(entry("05".repeat(32), kindTag = ShieldedActivityKindTag.WITHDRAWAL)))
        )
        assertEquals(emptySet<String>(), ids())
    }

    private fun receivedEntry(id: String, amountCredits: Long, cmx: ByteArray = ByteArray(0)) = ShieldedActivityEntry(
        id = id,
        direction = ShieldedActivityDirection.IN,
        timestampMs = 0L, // scan-derived: the SDK's unknown-time sentinel
        memo = null,
        kindTag = ShieldedActivityKindTag.RECEIVED,
        accountIndex = 0,
        amountCredits = amountCredits,
        feeCredits = null,
        status = ShieldedActivityStatus.CONFIRMED,
        noteCmxs = cmx
    )

    /** The wallet's OVK-recovered outgoing notes: [cmxs] (lowercase hex), values irrelevant here. */
    private fun ovkRecovered(vararg cmxs: String) =
        ShieldedNoteValues(own = emptyMap(), outgoing = cmxs.associateWith { 1L })

    @Test
    fun restoredOwnShield_receivedDuplicateIsDropped_aGenuineReceiveIsKept() = runBlocking {
        val own = "01".repeat(32)
        val genuine = "02".repeat(32)
        val snapshot = ShieldedActivitySnapshot(
            walletA,
            listOf(
                receivedEntry(own, 49_980_000L, ByteArray(32) { 0x0a }),
                receivedEntry(genuine, 12_345_000L, ByteArray(32) { 0x0b })
            )
        )
        lockCredits = { listOf(49_980_000L) }
        noteValues = { ovkRecovered("0a".repeat(32)) }
        val sync = sync()
        assertTrue(sync.applySnapshot(snapshot))
        assertEquals(setOf("shielded:0:$genuine"), ids())
        assertEquals(12_345L, dao.getAll().single().valueSatoshis)
    }

    @Test
    fun receiveOfTheLockAmountWithNoOvkRecord_isKept() = runBlocking {
        // A third-party payment of exactly the lock's note value: the wallet built none of its notes.
        val thirdParty = "01".repeat(32)
        lockCredits = { listOf(49_980_000L) }
        noteValues = { ovkRecovered("0c".repeat(32)) }
        val sync = sync()
        assertTrue(
            sync.applySnapshot(
                ShieldedActivitySnapshot(walletA, listOf(receivedEntry(thirdParty, 49_980_000L, ByteArray(32) { 0x0a })))
            )
        )
        assertEquals(setOf("shielded:0:$thirdParty"), ids())
    }

    @Test
    fun failedOutgoingNoteRead_throwsAndKeepsTheRows() = runBlocking {
        val own = "01".repeat(32)
        val sync = sync()
        assertTrue(
            sync.applySnapshot(
                ShieldedActivitySnapshot(walletA, listOf(receivedEntry(own, 49_980_000L, ByteArray(32) { 0x0a })))
            )
        )
        assertEquals(setOf("shielded:0:$own"), ids())

        // The lock is on file but the OVK evidence read fails: nothing is written, the pass retries.
        lockCredits = { listOf(49_980_000L) }
        noteValues = { throw ShieldedStoreReadException(IllegalStateException("db closed")) }
        try {
            sync.applySnapshot(
                ShieldedActivitySnapshot(
                    walletA,
                    listOf(receivedEntry(own, 49_980_000L, ByteArray(32) { 0x0a }), receivedEntry("02".repeat(32), 1_000L))
                )
            )
            org.junit.Assert.fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
        assertEquals(setOf("shielded:0:$own"), ids())

        // The retry with the evidence readable hides the duplicate.
        noteValues = { ovkRecovered("0a".repeat(32)) }
        assertTrue(
            sync.applySnapshot(
                ShieldedActivitySnapshot(walletA, listOf(receivedEntry(own, 49_980_000L, ByteArray(32) { 0x0a })))
            )
        )
        assertEquals(emptySet<String>(), ids())
    }

    @Test
    fun failedLockRead_throwsAndKeepsTheRows_noRowIsHiddenOnAGuess() = runBlocking {
        val own = "01".repeat(32)
        val genuine = "02".repeat(32)
        val sync = sync()
        // Before the lock evidence exists both rows show.
        assertTrue(
            sync.applySnapshot(
                ShieldedActivitySnapshot(walletA, listOf(receivedEntry(own, 49_980_000L), receivedEntry(genuine, 1_000L)))
            )
        )
        assertEquals(setOf("shielded:0:$own", "shielded:0:$genuine"), ids())

        lockCredits = { throw ShieldedStoreReadException(IllegalStateException("db closed")) }
        try {
            sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(receivedEntry(own, 49_980_000L))))
            org.junit.Assert.fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
        // Nothing of the failed pass was written.
        assertEquals(setOf("shielded:0:$own", "shielded:0:$genuine"), ids())
    }

    @Test
    fun undatedRows_formATrailingGroupInChainOrder_belowEveryL1Row() = runBlocking {
        val older = "01".repeat(32)
        val newer = "02".repeat(32)
        val sent = "03".repeat(32) // links no own note: no position
        positions = { mapOf("aa".repeat(32) to 2L, "bb".repeat(32) to 9L) }
        dao.insertAll(listOf(l1Row(l1Txid)))
        val sync = sync()
        sync.applySnapshot(
            ShieldedActivitySnapshot(
                walletA,
                listOf(
                    receivedEntry(older, 1_000L, ByteArray(32) { 0xaa.toByte() }),
                    entry(sent).copy(timestampMs = 0L),
                    receivedEntry(newer, 1_000L, ByteArray(32) { 0xbb.toByte() })
                )
            )
        )
        // Room's ORDER BY time DESC: the L1 row, then the undated group newest-first.
        assertEquals(
            listOf(l1Txid, "shielded:0:$newer", "shielded:0:$older", "shielded:0:$sent"),
            dao.getAll().map { it.rowId }
        )
        assertTrue(dao.getAll().filter { it.source == TxDisplayCacheEntry.SOURCE_SHIELDED }.all { it.time < 0 })
        assertTrue(dao.getAll().all { isUnknownDateHistoryRow(it.rowId, it.time) == (it.rowId != l1Txid) })
        // The L1-only oldest-time read is untouched by the sentinel.
        assertEquals(500L, dao.oldestTimeMs())

        // A failed note read keeps the rows.
        positions = { throw ShieldedStoreReadException(IllegalStateException("db closed")) }
        try {
            sync.applySnapshot(ShieldedActivitySnapshot(walletA, emptyList<ShieldedActivityEntry>() + receivedEntry(older, 1_000L)))
            org.junit.Assert.fail("expected ShieldedStoreReadException")
        } catch (expected: ShieldedStoreReadException) {
        }
        assertEquals(4, dao.getAll().size)
    }

    // ── Names and first-seen dates (MO-1248) ─────────────────────────────

    @Volatile
    private var nowMs = 1_000L

    /** The last scanned tree position ([ShieldedBalanceService.lastScannedNotePosition]); may throw. */
    @Volatile
    private var scannedPosition: () -> Long? = { 5L }

    private fun namedSync(): ShieldedHistoryRowSync {
        val service = mockk<ShieldedBalanceService>()
        service.delegateOwnershipsPerEntry()
        every { service.observeShieldedActivityOrNotReady() } returns activity
        coEvery { service.counterpartyOwnership(any(), any()) } answers { CounterpartyOwnership.UNKNOWN }
        coEvery { service.ownShieldLockNoteCredits(any()) } answers { lockCredits() }
        coEvery { service.notePositionsByCmx(any()) } answers { positions() }
        coEvery { service.lastScannedNotePosition(any()) } answers { scannedPosition() }
        coEvery { service.noteValuesByCmx(any()) } answers { noteValues() }
        coEvery { service.ownShieldedDefaultAddress(any()) } answers { ownAddress() }
        return ShieldedHistoryRowSync(
            service, dao, bus, { res ->
                if (res == de.schildbach.wallet_test.R.string.shielded_history_sent_to) "Sent to %1\$s" else "res:$res"
            },
            scope, Dispatchers.IO, retryDelayMs = 10L, replanDebounceMs = 10L,
            historyMeta = db.shieldedHistoryMetaDao(),
            clock = { nowMs }
        )
    }

    private fun receipt(id: String, noteByte: Int) = ShieldedActivityEntry(
        id = id,
        direction = ShieldedActivityDirection.IN,
        timestampMs = 0L,
        memo = null,
        kindTag = ShieldedActivityKindTag.RECEIVED,
        accountIndex = 0,
        amountCredits = 1_000_000_000L,
        feeCredits = null,
        status = ShieldedActivityStatus.CONFIRMED,
        noteCmxs = ByteArray(32) { noteByte.toByte() }
    )

    private fun tip(id: String, address: ByteArray) = ShieldedActivityEntry(
        id = id,
        direction = ShieldedActivityDirection.OUT,
        timestampMs = 2_000L,
        memo = null,
        kindTag = ShieldedActivityKindTag.SENT,
        accountIndex = 0,
        amountCredits = 1_000_000_000L,
        feeCredits = 1_000L,
        status = ShieldedActivityStatus.PENDING,
        counterparty = address
    )

    private suspend fun shieldedRow(id: String) = dao.getEntriesByIds(listOf("shielded:0:$id")).singleOrNull()

    @Test
    fun aSentRowToARecordedAddress_isNamed_andListedForTheRecipient_anUnknownOneIsNot() = runBlocking {
        val sync = namedSync()
        val aliceAddress = ByteArray(43) { 7 }
        db.shieldedHistoryMetaDao().upsertTipRecipient(
            de.schildbach.wallet.database.entity.ShieldedTipRecipient("07".repeat(43), "AliceId", "alice", "Alice", 1L)
        )
        val a = "0a".repeat(32)
        val b = "0b".repeat(32)
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(tip(a, aliceAddress), tip(b, ByteArray(43) { 8 }))))

        assertEquals("Sent to Alice", shieldedRow(a)?.title)
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_pending}", shieldedRow(a)?.statusText)
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_sent}", shieldedRow(b)?.title)
        // The recipient's profile lists exactly the payments to them, with History's amount and state.
        val forAlice = dao.getByContactUserId("AliceId")
        assertEquals(listOf("shielded:0:$a"), forAlice.map { it.rowId })
        assertEquals(-1_000_000L, forAlice.single().valueSatoshis)

        // A payment to another identity publishing the same address: the rows of that address
        // can no longer be told apart, so none is named or listed on a profile (fail closed).
        db.shieldedHistoryMetaDao().upsertTipRecipient(
            de.schildbach.wallet.database.entity.ShieldedTipRecipient("07".repeat(43), "BobId", "bob", null, 2L)
        )
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(tip(a, aliceAddress), tip(b, ByteArray(43) { 8 }))))
        assertEquals("res:${de.schildbach.wallet_test.R.string.transaction_row_status_sent}", shieldedRow(a)?.title)
        assertTrue(dao.getByContactUserId("AliceId").isEmpty())
        assertTrue(dao.getByContactUserId("BobId").isEmpty())
        db.shieldedHistoryMetaDao().deleteTipRecipient("07".repeat(43), "BobId")
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(tip(a, aliceAddress), tip(b, ByteArray(43) { 8 }))))
        assertEquals("Sent to Alice", shieldedRow(a)?.title)

        // The SDK retires the row (platform#6886) and writes a corrected one under another id:
        // the old row goes, the new one is named by the same address.
        val c = "0c".repeat(32)
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(tip(c, aliceAddress))))
        assertEquals(null, shieldedRow(a))
        assertEquals("Sent to Alice", shieldedRow(c)?.title)
        assertEquals(listOf("shielded:0:$c"), dao.getByContactUserId("AliceId").map { it.rowId })
    }

    @Test
    fun receipts_areDatedByFirstSight_onlyAfterTheFirstSync_andKeepThatDate() = runBlocking {
        val sync = namedSync()
        val historic = "01".repeat(32)
        positions = { mapOf("01".repeat(32) to 5L) }

        // During the first sync (a restore): undated, and no baseline yet.
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(receipt(historic, 1))), syncReady = false)
        assertTrue(isUnknownDateHistoryRow("shielded:0:$historic", checkNotNull(shieldedRow(historic)).time))
        assertEquals(null, db.shieldedHistoryMetaDao().getBaseline(walletA))

        // The first sync finished: what it found stays "Date unknown".
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(receipt(historic, 1))), syncReady = true)
        assertEquals(5L, db.shieldedHistoryMetaDao().getBaseline(walletA)?.maxNotePosition)
        assertTrue(isUnknownDateHistoryRow("shielded:0:$historic", checkNotNull(shieldedRow(historic)).time))

        // A payment arrives: dated when first seen, at the top of History.
        val fresh = "02".repeat(32)
        positions = { mapOf("01".repeat(32) to 5L, "02".repeat(32) to 9L) }
        nowMs = 50_000L
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(receipt(historic, 1), receipt(fresh, 2))),
            syncReady = true
        )
        assertEquals(50_000L, shieldedRow(fresh)?.time)
        assertEquals(fresh.let { "shielded:0:$it" }, dao.getAll().maxByOrNull { it.time }?.rowId)

        // Later passes, and a replacement of its row, keep the first sight.
        nowMs = 90_000L
        val replaced = "03".repeat(32)
        sync.applySnapshot(
            ShieldedActivitySnapshot(walletA, listOf(receipt(historic, 1), receipt(replaced, 2))),
            syncReady = true
        )
        assertEquals(null, shieldedRow(fresh))
        assertEquals(50_000L, shieldedRow(replaced)?.time)
    }

    /** The first identity's shielded account (Orchard account `0x40000000 + identity index`). */
    private val identityAccount = 0x40000000

    private suspend fun identityRowTime(id: String): Long =
        dao.getEntriesByIds(listOf("shielded:$identityAccount:$id")).single().time

    @Test
    fun anIdentityAccountsOldReceipts_foundAfterTheFirstSync_stayUndated_newOnesAreDated() = runBlocking {
        val sync = namedSync()
        // A restore: the wallet's own account finished first, with no note of its own, having
        // scanned the tree up to position 100. The identity's account is not scanned yet.
        scannedPosition = { 100L }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, emptyList()), syncReady = true)
        assertEquals(100L, db.shieldedHistoryMetaDao().getBaseline(walletA)?.maxNotePosition)

        // The identity's account catches up: its old receipts (up to the very last scanned
        // position) are history, and one that arrived meanwhile is dated when first seen.
        val old = receipt("01".repeat(32), 1).copy(accountIndex = identityAccount)
        val last = receipt("02".repeat(32), 2).copy(accountIndex = identityAccount)
        val arrived = receipt("03".repeat(32), 3).copy(accountIndex = identityAccount)
        positions = { mapOf("01".repeat(32) to 40L, "02".repeat(32) to 100L, "03".repeat(32) to 101L) }
        scannedPosition = { 101L }
        nowMs = 50_000L
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(old, last, arrived)), syncReady = true)

        for (id in listOf(old.id, last.id)) {
            assertTrue(isUnknownDateHistoryRow("shielded:$identityAccount:$id", identityRowTime(id)))
        }
        assertEquals(50_000L, identityRowTime(arrived.id))
        assertEquals(100L, db.shieldedHistoryMetaDao().getBaseline(walletA)?.maxNotePosition)
    }

    /** The real service's answer for a stored index of 0, which [completedEmpty] tells apart. */
    private fun scannedPositionAtIndexZero(completedEmpty: Boolean): Long? = runBlocking {
        val source = mockk<ShieldedSource>()
        coEvery { source.lastSyncedNoteIndex(any(), 0) } returns 0L
        coEvery { source.completedEmptyScan(any(), 0) } returns completedEmpty
        ShieldedBalanceServiceImpl(
            source = source,
            dashPayConfig = mockk<DashPayConfig>(relaxed = true),
            shieldedDbPath = { "db" },
            displayHrp = { "tdash" },
            fundingSelection = de.schildbach.wallet.payments.FundingSelectionLock()
        ).lastScannedNotePosition(walletA)
    }

    @Test
    fun aFirstSyncOfAnEmptyTree_setsABaseline_soTheVeryFirstReceiptIsDated() = runBlocking {
        val sync = namedSync()
        scannedPosition = { scannedPositionAtIndexZero(completedEmpty = true) }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, emptyList()), syncReady = true)

        val first = "01".repeat(32)
        positions = { mapOf(first to 0L) }
        scannedPosition = { 0L }
        nowMs = 50_000L
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(receipt(first, 1))), syncReady = true)
        assertEquals(50_000L, shieldedRow(first)?.time)
    }

    @Test
    fun anIndexRewoundByARescan_setsNoBaseline_andDatesNoHistory() = runBlocking {
        val sync = namedSync()
        val historic = "01".repeat(32)
        positions = { mapOf(historic to 5L) }
        scannedPosition = { scannedPositionAtIndexZero(completedEmpty = false) }
        sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(receipt(historic, 1))), syncReady = true)
        assertEquals(null, db.shieldedHistoryMetaDao().getBaseline(walletA))
        val row = checkNotNull(shieldedRow(historic))
        assertTrue(isUnknownDateHistoryRow(row.rowId, row.time))
    }

    @Test
    fun anUnreadableOrUnrecordedScanPosition_postponesTheBaseline() = runBlocking {
        val sync = namedSync()
        val snapshot = ShieldedActivitySnapshot(walletA, listOf(receipt("01".repeat(32), 1)))
        positions = { mapOf("01".repeat(32) to 5L) }

        // Unreadable: the pass fails (and is retried), nothing written.
        scannedPosition = { throw ShieldedStoreReadException(IllegalStateException("down")) }
        try {
            sync.applySnapshot(snapshot, syncReady = true)
            fail("a failed read must fail the pass")
        } catch (e: ShieldedStoreReadException) {
            // expected
        }
        assertTrue(dao.getAll().isEmpty())
        assertEquals(null, db.shieldedHistoryMetaDao().getBaseline(walletA))

        // None recorded: the rows are written, undated, still without a baseline.
        scannedPosition = { null }
        sync.applySnapshot(snapshot, syncReady = true)
        val undated = checkNotNull(shieldedRow("01".repeat(32)))
        assertTrue(isUnknownDateHistoryRow(undated.rowId, undated.time))
        assertEquals(null, db.shieldedHistoryMetaDao().getBaseline(walletA))

        // Once it reads, the baseline is set from it.
        scannedPosition = { 30L }
        sync.applySnapshot(snapshot, syncReady = true)
        assertEquals(30L, db.shieldedHistoryMetaDao().getBaseline(walletA)?.maxNotePosition)
    }

    @Test
    fun aFailedFirstSeenRead_writesNothing() = runBlocking {
        val sync = namedSync()
        positions = { throw ShieldedStoreReadException(IllegalStateException("down")) }
        try {
            sync.applySnapshot(ShieldedActivitySnapshot(walletA, listOf(receipt("01".repeat(32), 1))), syncReady = true)
            fail("a failed read must fail the pass")
        } catch (e: ShieldedStoreReadException) {
            // expected: the pass is retried, nothing written
        }
        assertTrue(dao.getAll().isEmpty())
        assertEquals(null, db.shieldedHistoryMetaDao().getBaseline(walletA))
    }

}

/**
 * Stub [ShieldedBalanceService.counterpartyOwnerships] (the sync's batch read) on a mock
 * as the per-entry [ShieldedBalanceService.counterpartyOwnership] its test stubs.
 */
internal fun ShieldedBalanceService.delegateOwnershipsPerEntry() {
    val service = this
    io.mockk.coEvery { service.counterpartyOwnerships(any(), any()) } coAnswers {
        val walletIdHex = firstArg<String>()
        secondArg<List<ShieldedActivityEntry>>().associate {
            shieldedHistoryRowId(it.accountIndex, it.id) to service.counterpartyOwnership(walletIdHex, it)
        }
    }
}
