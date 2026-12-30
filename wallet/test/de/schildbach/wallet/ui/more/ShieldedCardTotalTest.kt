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

package de.schildbach.wallet.ui.more

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.ui.main.homeShieldedBalance
import de.schildbach.wallet.util.viewModels.MainCoroutineRule
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.util.observe
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * MO-1242: the More screen's Shielded card shows Shielded and Identity Shielded added together,
 * by Home's rule, and never one part, a cached or a held figure as if it were the total.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShieldedCardTotalTest {
    @get:Rule
    val mainRule = MainCoroutineRule(UnconfinedTestDispatcher())

    private val live = Dash.parse("2.5")
    private val cached = Dash.parse("2")
    private val known = IdentityShieldedBalance.Known(Dash.parse("0.5"))
    private val unknown = IdentityShieldedBalance.Unknown
    private val none = IdentityShieldedBalance.None
    private val pending = ShieldedCardTotal.WithIdentity(null)

    private fun total(
        identity: IdentityShieldedBalance,
        status: ShieldedSyncStatus = ShieldedSyncStatus.READY,
        reconciling: Boolean = false,
        held: Boolean = false
    ) = shieldedCardTotal(status, live, reconciling, held, identity)

    private fun display(
        total: ShieldedCardTotal?,
        status: ShieldedSyncStatus = ShieldedSyncStatus.READY,
        hide: Boolean = false,
        unreadable: Boolean = false,
        reconciling: Boolean = false,
        displayPending: Boolean = false
    ) = mapShieldedCardDisplay(
        status,
        hasShieldedContext = true,
        cachedBalance = cached,
        balanceUnreadable = unreadable,
        spendReconciling = reconciling,
        hideBalance = hide,
        displayPending = displayPending,
        total = total
    )

    @Test
    fun `with an identity the sum shows once both parts are known, as Home adds them`() {
        val sum = total(known)
        assertEquals(ShieldedCardTotal.WithIdentity(Dash.parse("3")), sum)
        assertEquals(homeShieldedBalance(ShieldedSyncStatus.READY, live, false, known), Dash.parse("3"))
        assertEquals(ShieldedCardDisplay.TOTAL_AMOUNT, display(sum))
    }

    @Test
    fun `with an identity anything not known is syncing, never a part or the cached figure`() {
        val notReady = listOf(ShieldedSyncStatus.NOT_READY, ShieldedSyncStatus.SYNCING)
        val cases = notReady.map { it to total(known, status = it) } +
            notReady.map { it to total(unknown, status = it) } +
            listOf(
                total(known, reconciling = true),
                total(known, held = true),
                total(unknown),
                total(unknown, reconciling = true),
                total(unknown, held = true)
            ).map { ShieldedSyncStatus.READY to it }
        cases.forEachIndexed { i, (status, total) ->
            assertEquals("case $i", pending, total)
            assertEquals("case $i", ShieldedCardDisplay.SYNCING, display(total, status))
        }
    }

    @Test
    fun `without an identity the card keeps its own rule in every state`() {
        for (status in ShieldedSyncStatus.values()) {
            for (flag in listOf(false, true)) {
                assertEquals(ShieldedCardTotal.ShieldedOnly, total(none, status, reconciling = flag, held = flag))
            }
        }
        assertEquals(ShieldedCardDisplay.LIVE_AMOUNT, display(ShieldedCardTotal.ShieldedOnly))
        assertEquals(
            ShieldedCardDisplay.CACHED_AMOUNT,
            display(ShieldedCardTotal.ShieldedOnly, ShieldedSyncStatus.SYNCING)
        )
    }

    @Test
    fun `after a rescan and a restart the cached Shielded figure never shows as the total`() = runBlocking {
        // The rescan cleared the identity record, but the identity's notes and the cached
        // Shielded-only figure remain: the service says Unknown until the id is recovered.
        val status = MutableStateFlow(ShieldedSyncStatus.NOT_READY)
        val identity = MutableStateFlow<IdentityShieldedBalance>(unknown)
        val totals = totals(identity, status)
        suspend fun answer() = withTimeout(5_000) { totals.take(2).toList().last() }
        suspend fun shown(): ShieldedCardDisplay {
            val latest = withTimeoutOrNull(200) { totals.take(2).toList().last() }
            return display(latest ?: pending, status.value)
        }

        assertEquals(ShieldedCardDisplay.SYNCING, shown())
        status.value = ShieldedSyncStatus.SYNCING
        assertEquals(ShieldedCardDisplay.SYNCING, shown())
        status.value = ShieldedSyncStatus.READY
        assertEquals(ShieldedCardDisplay.SYNCING, shown())
        identity.value = known
        assertEquals(ShieldedCardTotal.WithIdentity(Dash.parse("3")), answer())
        assertEquals(ShieldedCardDisplay.TOTAL_AMOUNT, shown())

        // Only a wallet reported to have none gets its cached figure back.
        status.value = ShieldedSyncStatus.SYNCING
        identity.value = none
        assertEquals(ShieldedCardDisplay.CACHED_AMOUNT, shown())
    }

    @Test
    fun `before the first answer the cached figure does not show`() {
        for (status in ShieldedSyncStatus.values()) {
            assertEquals(ShieldedCardDisplay.SYNCING, display(null, status))
        }
    }

    @Test
    fun `autohide wins over everything`() {
        listOf(null, ShieldedCardTotal.ShieldedOnly, pending, total(known)).forEach {
            assertEquals(ShieldedCardDisplay.HIDDEN, display(it, hide = true))
        }
    }

    private fun totals(
        identity: Flow<IdentityShieldedBalance>,
        status: Flow<ShieldedSyncStatus> = flowOf(ShieldedSyncStatus.READY)
    ) = shieldedCardTotalFlow(
        live = flowOf(live),
        status = status,
        reconciling = flowOf(false),
        held = flowOf(false),
        identity = identity,
        onError = { _, _ -> },
        retryDelayMs = { 0L }
    )

    @Test
    fun `a failing identity read is unknown and is retried`() = runBlocking {
        var reads = 0
        val failingOnce = flow {
            if (reads++ == 0) throw java.io.IOException("unreadable")
            emit(known)
        }
        val expected = listOf(pending, ShieldedCardTotal.WithIdentity(Dash.parse("3")))
        assertEquals(expected, totals(failingOnce).take(2).toList())
    }

    @Test
    fun `the flow reports a wallet without an identity`() = runBlocking {
        assertEquals(listOf(pending, ShieldedCardTotal.ShieldedOnly), totals(flowOf(none)).toList())
    }

    @Test
    fun `a retained sum shows only while every current signal allows it`() {
        val sum = total(known)
        assertEquals(ShieldedCardDisplay.TOTAL_AMOUNT, display(sum))
        assertEquals(ShieldedCardDisplay.SYNCING, display(sum, ShieldedSyncStatus.NOT_READY))
        assertEquals(ShieldedCardDisplay.SYNCING, display(sum, ShieldedSyncStatus.SYNCING))
        assertEquals(ShieldedCardDisplay.SYNCING, display(sum, reconciling = true))
        assertEquals(ShieldedCardDisplay.SYNCING, display(sum, displayPending = true))
        assertEquals(ShieldedCardDisplay.SYNCING, display(sum, unreadable = true))
    }

    @Test
    fun `every collection starts unknown, so nothing shown before a stop is kept`() = runBlocking {
        val identity = MutableStateFlow<IdentityShieldedBalance>(known)
        val totals = totals(identity)
        // At most this long: a flow that skips the first emission would wait for a second one.
        suspend fun firstTwo() = withTimeout(5_000) { totals.take(2).toList() }
        val sum = ShieldedCardTotal.WithIdentity(Dash.parse("3"))
        assertEquals(listOf(pending, sum), firstTwo())
        assertEquals("the next start", listOf(pending, sum), firstTwo())

        // Shielded only before the stop, and an identity appeared meanwhile.
        identity.value = none
        assertEquals(ShieldedCardTotal.ShieldedOnly, firstTwo().last())
        identity.value = unknown
        assertEquals(pending, totals.first())
    }

    @Test
    fun `on a start the total clears before the observers registered after it render`() = runBlocking {
        // The card's wiring: one observer per flow, each collecting again at every start.
        val owner = TestOwner()
        val status = MutableStateFlow(ShieldedSyncStatus.READY)
        // The identity read answers at the first start and is still running at the next one.
        var starts = 0
        val identity = flow<IdentityShieldedBalance> {
            if (starts++ == 0) emit(known)
            awaitCancellation()
        }
        var latest: ShieldedCardTotal? = null
        val rendered = mutableListOf<ShieldedCardDisplay>()
        totals(identity, status).observe(owner) {
            latest = it
            rendered += display(latest, status.value)
        }
        status.observe(owner) { rendered += display(latest, it) }
        owner.registry.currentState = Lifecycle.State.STARTED
        assertEquals(ShieldedCardDisplay.TOTAL_AMOUNT, rendered.last())

        owner.registry.currentState = Lifecycle.State.CREATED
        rendered.clear()
        owner.registry.currentState = Lifecycle.State.STARTED
        assertEquals(2, starts)
        assertEquals(setOf(ShieldedCardDisplay.SYNCING), rendered.toSet())
        owner.registry.currentState = Lifecycle.State.DESTROYED
    }

    /** Observations of the service's identity balance by [overService]: begun, and running now. */
    private var observed = 0
    private var observing = 0

    /**
     * The card over a service whose identity reads answer when [reads] emits; each total it gives.
     * The service's identity balance never has a second observer.
     */
    private fun overService(
        status: MutableStateFlow<ShieldedSyncStatus>,
        reconciling: MutableStateFlow<Boolean>,
        reads: MutableSharedFlow<IdentityShieldedBalance>,
        test: suspend (List<ShieldedCardTotal>) -> Unit
    ) = runBlocking {
        val service = mockk<ShieldedBalanceService> {
            every { shieldedSyncStatus } returns status
            every { shieldedSpendReconciling } returns reconciling
            every { observeIdentityShieldedBalance() } answers {
                reads.onStart {
                    observed++
                    assertEquals("one observation at a time", 1, ++observing)
                    emit(unknown)
                }.onCompletion { observing-- }
            }
        }
        val values = mutableListOf<ShieldedCardTotal>()
        val job = launch(Dispatchers.Unconfined) {
            shieldedCardTotalFlow(
                live = MutableStateFlow(live),
                status = status,
                reconciling = reconciling,
                held = MutableStateFlow(false),
                identity = cardIdentityShieldedBalance(service),
                onError = { e, _ -> throw e }
            ).collect { values += it }
        }
        test(values)
        assertEquals(1, observing)
        job.cancelAndJoin()
        assertEquals(0, observing)
    }

    @Test
    fun `after a spend from Identity Shielded the old amount is never added again`() {
        val reconciling = MutableStateFlow(false)
        val reads = MutableSharedFlow<IdentityShieldedBalance>()
        overService(MutableStateFlow(ShieldedSyncStatus.READY), reconciling, reads) { values ->
            reads.emit(known)
            assertEquals(ShieldedCardTotal.WithIdentity(Dash.parse("3")), values.last())
            reconciling.value = true
            assertEquals(pending, values.last())
            reconciling.value = false // settled, and the new read is busy
            assertEquals(pending, values.last())
            reads.emit(IdentityShieldedBalance.Known(Dash.parse("0.2")))
            val sums = listOf("3", "2.7").map { ShieldedCardTotal.WithIdentity(Dash.parse(it)) }
            assertEquals(listOf(pending, sums[0], pending, sums[1]), values)
            assertEquals("at first, when the spend began, and when it settled", 3, observed)
        }
    }

    @Test
    fun `a wallet without an identity keeps its own rule while syncing and through a spend`() {
        val status = MutableStateFlow(ShieldedSyncStatus.SYNCING)
        val reconciling = MutableStateFlow(false)
        val reads = MutableSharedFlow<IdentityShieldedBalance>()
        overService(status, reconciling, reads) { values ->
            reads.emit(none)
            status.value = ShieldedSyncStatus.READY
            reconciling.value = true
            reconciling.value = false
            assertEquals(listOf(pending, ShieldedCardTotal.ShieldedOnly), values)
            assertEquals("never observed anew, which would start unknown", 1, observed)

            // An identity appears: no longer known to be none, until its balance is read.
            reads.emit(unknown)
            assertEquals(pending, values.last())
            reads.emit(known)
            assertEquals(ShieldedCardTotal.WithIdentity(Dash.parse("3")), values.last())
        }
    }

    @Test
    fun `an identity that appears during a spend adds only an amount read after it settled`() {
        val reconciling = MutableStateFlow(false)
        val reads = MutableSharedFlow<IdentityShieldedBalance>()
        overService(MutableStateFlow(ShieldedSyncStatus.READY), reconciling, reads) { values ->
            reads.emit(none)
            reconciling.value = true
            reads.emit(known)
            assertEquals(pending, values.last())
            reads.emit(known)
            assertEquals("read during the spend", pending, values.last())
            reconciling.value = false
            assertEquals(pending, values.last())
            reads.emit(known)
            assertEquals(ShieldedCardTotal.WithIdentity(Dash.parse("3")), values.last())
        }
    }

    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.CREATED }
        override val lifecycle: Lifecycle get() = registry
    }
}
