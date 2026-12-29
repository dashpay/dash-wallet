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
import kotlinx.coroutines.flow.MutableStateFlow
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
        held: Boolean = false
    ) = shieldedCardTotal(status, live, reconciling, held, identity)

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
    fun `after a rescan and a restart the cached Shielded figure never shows as the total`() = runBlocking {
        // The rescan cleared the identity record, but the identity's notes and the cached
        // Shielded-only figure remain: the service says Unknown until the id is recovered.
        val status = MutableStateFlow(ShieldedSyncStatus.NOT_READY)
        val identity = MutableStateFlow<IdentityShieldedBalance>(unknown)
        val totals = totals(identity, status)
        suspend fun shown() = display(totals.first(), status.value)

        assertEquals(ShieldedCardDisplay.SYNCING, shown())
        status.value = ShieldedSyncStatus.SYNCING
        assertEquals(ShieldedCardDisplay.SYNCING, shown())
        status.value = ShieldedSyncStatus.READY
        assertEquals(ShieldedCardDisplay.SYNCING, shown())
        identity.value = known
        assertEquals(ShieldedCardTotal.WithIdentity(Dash.parse("3")), totals.first())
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
        assertEquals(ShieldedCardTotal.ShieldedOnly, totals(flowOf(none)).first())
    }
}
