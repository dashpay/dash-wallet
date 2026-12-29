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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.service.platform.sdk.observeSettledIdentityShieldedBalance
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.money.Dash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shielded amount the home header adds to the L1 total
 * ([homeShieldedBalance]): the raw store balance when READY and no shielded
 * spend is reconciling, otherwise unknown (null) — never the transient zero
 * the pool reads while not READY, never a pre-spend amount that live Core may
 * already count, and never the install-wide last-known balance (it can't be
 * proven to belong to the loaded wallet).
 */
class HomeShieldedBalanceTest {

    private val live = Dash.parse("2.5")
    private val none = IdentityShieldedBalance.None

    @Test
    fun `READY uses the live balance`() {
        assertEquals(live, homeShieldedBalance(ShieldedSyncStatus.READY, live, false, none))
    }

    @Test
    fun `READY with nothing shielded is zero`() {
        assertEquals(Dash.ZERO, homeShieldedBalance(ShieldedSyncStatus.READY, Dash.ZERO, false, none))
    }

    @Test
    fun `a funded READY wallet counts regardless of platform identity`() {
        // identity-free wallets bind when the shielded flag is on (fund → shield → create identity);
        // the selector has no identity input at all
        assertEquals(live, homeShieldedBalance(ShieldedSyncStatus.READY, live, false, none))
    }

    /**
     * thepastaclaw (B1): the header ADDS this amount to live Core. After a
     * Shielded → own-Core withdrawal Core can see the payout before the store
     * reflects the debit, so a pre-spend figure would be counted twice: while
     * a spend reconciles the amount is pending, even when READY.
     */
    @Test
    fun `reconciling and READY is pending`() {
        assertNull(homeShieldedBalance(ShieldedSyncStatus.READY, live, true, none))
        assertNull(homeShieldedBalance(ShieldedSyncStatus.SYNCING, live, true, none))
    }

    @Test
    fun `the flow is pending while a spend reconciles, then shows the settled balance`() = runBlocking {
        val reconciling = kotlinx.coroutines.flow.MutableStateFlow(true)
        val values = mutableListOf<Dash?>()
        val job = launch {
            homeShieldedBalanceFlow(
                enabledFlag = flowOf(true),
                live = { flowOf(live) },
                status = { flowOf(ShieldedSyncStatus.READY) },
                reconciling = { reconciling },
                identity = { flowOf(none) },
                onError = { _, _ -> },
                retryDelayMs = { 0L }
            ).collect { values += it }
        }
        kotlinx.coroutines.withTimeout(5_000) { while (values.isEmpty()) kotlinx.coroutines.delay(5) }
        reconciling.value = false
        kotlinx.coroutines.withTimeout(5_000) { while (values.size < 2) kotlinx.coroutines.delay(5) }
        job.cancel()
        assertEquals(listOf<Dash?>(null, live), values)
    }

    @Test
    fun `not ready is unknown, never the transient zero`() {
        assertNull(homeShieldedBalance(ShieldedSyncStatus.NOT_READY, Dash.ZERO, false, none))
        assertNull(homeShieldedBalance(ShieldedSyncStatus.SYNCING, Dash.ZERO, false, none))
    }

    // ── Identity Shielded balance (MO-1242) ───────────────────────────────

    @Test
    fun `a known Identity Shielded balance is added to the wallet's`() {
        val identity = IdentityShieldedBalance.Known(Dash.parse("0.5"))
        assertEquals(Dash.parse("3"), homeShieldedBalance(ShieldedSyncStatus.READY, live, false, identity))
    }

    @Test
    fun `an unknown Identity Shielded balance makes the shielded part unknown, never zero`() {
        assertNull(homeShieldedBalance(ShieldedSyncStatus.READY, live, false, IdentityShieldedBalance.Unknown))
    }

    @Test
    fun `a known Identity Shielded balance does not make a not-ready or reconciling wallet known`() {
        val identity = IdentityShieldedBalance.Known(Dash.parse("0.5"))
        assertNull(homeShieldedBalance(ShieldedSyncStatus.SYNCING, live, false, identity))
        assertNull(homeShieldedBalance(ShieldedSyncStatus.READY, live, true, identity))
    }

    @Test
    fun `the flow is pending while the Identity Shielded balance is unknown`() = runBlocking {
        val result = homeShieldedBalanceFlow(
            enabledFlag = flowOf(true),
            live = { flowOf(live) },
            status = { flowOf(ShieldedSyncStatus.READY) },
            reconciling = { flowOf(false) },
            identity = {
                flowOf(IdentityShieldedBalance.Unknown, IdentityShieldedBalance.Known(Dash.parse("0.5")))
            },
            onError = { _, _ -> },
            retryDelayMs = { 0L }
        ).take(2).toList()
        assertEquals(listOf(null, Dash.parse("3")), result)
    }

    @Test
    fun `the flag read as disabled is zero whatever the Identity Shielded balance`() = runBlocking {
        val result = homeShieldedBalanceFlow(
            enabledFlag = flowOf(false),
            live = { flowOf(live) },
            status = { flowOf(ShieldedSyncStatus.READY) },
            reconciling = { flowOf(false) },
            identity = { flowOf(IdentityShieldedBalance.Unknown) },
            onError = { _, _ -> },
            retryDelayMs = { 0L }
        ).take(1).toList()
        assertEquals(listOf(Dash.ZERO), result)
    }

    @Test
    fun `after a spend from Identity Shielded the old amount is never added again`() = runBlocking {
        val status = MutableStateFlow(ShieldedSyncStatus.READY)
        val reconciling = MutableStateFlow(false)
        val reads = MutableSharedFlow<IdentityShieldedBalance>()
        val service = mockk<ShieldedBalanceService> {
            every { shieldedSyncStatus } returns status
            every { shieldedSpendReconciling } returns reconciling
            every { observeIdentityShieldedBalance() } answers {
                reads.onStart { emit(IdentityShieldedBalance.Unknown) }
            }
        }
        val values = mutableListOf<Dash?>()
        val job = launch(Dispatchers.Unconfined) {
            homeShieldedBalanceFlow(
                enabledFlag = flowOf(true),
                live = { MutableStateFlow(live) },
                status = { status },
                reconciling = { reconciling },
                identity = { service.observeSettledIdentityShieldedBalance() },
                onError = { _, _ -> }
            ).collect { values += it }
        }
        reads.emit(IdentityShieldedBalance.Known(Dash.parse("0.5")))
        assertEquals(Dash.parse("3"), values.last())
        reconciling.value = true
        assertNull(values.last())
        reconciling.value = false // settled, and the new read is busy
        assertNull(values.last())
        reads.emit(IdentityShieldedBalance.Known(Dash.parse("0.2")))
        assertEquals(listOf(null, Dash.parse("3"), null, Dash.parse("2.7")), values)
        job.cancel()
    }

    // ── homeShieldedBalanceFlow: fail closed on read errors ──────────────

    private fun flowUnder(enabledFlag: kotlinx.coroutines.flow.Flow<Boolean>) = homeShieldedBalanceFlow(
        enabledFlag = enabledFlag,
        live = { flowOf(Dash(500L)) },
        status = { flowOf(ShieldedSyncStatus.READY) },
        reconciling = { flowOf(false) },
        identity = { flowOf(none) },
        onError = { _, _ -> },
        retryDelayMs = { 0L }
    )

    /**
     * thepastaclaw (7005fe2b1): an unreadable feature flag is unknown — never
     * "disabled" — so the header shows pending (null), not a zero, and the
     * branch recovers once the flag reads.
     */
    @Test
    fun anUnreadableFlag_isPending_notZero_andRecovers() = runBlocking {
        var reads = 0
        val flag = flow {
            if (reads++ == 0) throw java.io.IOException("datastore unreadable")
            emit(true)
        }
        assertEquals(listOf(null, Dash(500L)), flowUnder(flag).take(2).toList())
    }

    @Test
    fun aFlagReadAsDisabled_isZero() = runBlocking {
        assertEquals(listOf(Dash.ZERO), flowUnder(flowOf(false)).take(1).toList())
    }

    @Test
    fun aFailingLiveRead_isPending_andRecovers() = runBlocking {
        var reads = 0
        val result = homeShieldedBalanceFlow(
            enabledFlag = flowOf(true),
            live = {
                flow {
                    if (reads++ == 0) throw IllegalStateException("room closed")
                    emit(Dash(700L))
                }
            },
            status = { flowOf(ShieldedSyncStatus.READY) },
            reconciling = { flowOf(false) },
            identity = { flowOf(none) },
            onError = { _, _ -> },
            retryDelayMs = { 0L }
        ).take(2).toList()
        assertEquals(listOf(null, Dash(700L)), result)
    }
}
