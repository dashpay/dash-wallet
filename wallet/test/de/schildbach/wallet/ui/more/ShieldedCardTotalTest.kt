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

import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.ui.main.homeShieldedBalance
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.money.Dash
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * MO-1242: the More screen's Shielded card shows Shielded and Identity Shielded added together,
 * by Home's rule, and never one part, a cached or a held figure as if it were the total.
 */
class ShieldedCardTotalTest {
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
        held: Boolean = false,
        registered: Boolean = identity != none
    ) = shieldedCardTotal(status, live, reconciling, held, identity, registered)

    private fun display(
        total: ShieldedCardTotal?,
        status: ShieldedSyncStatus = ShieldedSyncStatus.READY,
        hide: Boolean = false
    ) = mapShieldedCardDisplay(
        status,
        hasShieldedContext = true,
        cachedBalance = cached,
        balanceUnreadable = false,
        spendReconciling = false,
        hideBalance = hide,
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
    fun `before the runtime is up a wallet that stores no identity keeps its own rule`() {
        // The service answers Unknown to every wallet until then: without this a fresh wallet
        // would say "Syncing…" forever instead of its zero, and a relaunch would hide the cache.
        assertEquals(
            ShieldedCardTotal.ShieldedOnly,
            total(unknown, ShieldedSyncStatus.NOT_READY, registered = false)
        )
        // Up, and still unknown without a stored id: an identity's notes are held, its id not recovered.
        for (status in listOf(ShieldedSyncStatus.SYNCING, ShieldedSyncStatus.READY)) {
            assertEquals(pending, total(unknown, status, registered = false))
        }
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

    private fun totals(identity: Flow<IdentityShieldedBalance>, registeredId: Flow<String?>) = shieldedCardTotalFlow(
        live = flowOf(live),
        status = flowOf(ShieldedSyncStatus.READY),
        reconciling = flowOf(false),
        held = flowOf(false),
        identity = identity,
        registeredIdentityId = registeredId,
        onError = { _, _ -> },
        retryDelayMs = { 0L }
    )

    @Test
    fun `a failing identity read is unknown and is retried`() = runBlocking {
        fun <T> failingOnce(value: T): Flow<T> {
            var reads = 0
            return flow {
                if (reads++ == 0) throw java.io.IOException("unreadable")
                emit(value)
            }
        }
        val expected = listOf(pending, ShieldedCardTotal.WithIdentity(Dash.parse("3")))
        assertEquals(expected, totals(failingOnce(known), flowOf("id")).take(2).toList())
        assertEquals(expected, totals(flowOf(known), failingOnce<String?>("id")).take(2).toList())
    }

    @Test
    fun `the flow reports a wallet without an identity`() = runBlocking {
        assertEquals(ShieldedCardTotal.ShieldedOnly, totals(flowOf(none), flowOf(null)).first())
    }
}
