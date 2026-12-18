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

package de.schildbach.wallet.ui

import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetail
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetailState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Platform activity sheet publishes through ONE stream of the latest feed state and row
 * (MO-1248): a row update arriving after the feed moved on can never republish the older state.
 */
class PlatformActivityViewsTest {
    private fun detail(statusRes: Int, timestampMs: Long = 0L) = PlatformActivityDetail(
        titleRes = 1, iconType = 0, principalDuffs = 1, outgoing = false, signless = false, feeDuffs = null,
        timestampMs = timestampMs, statusRes = statusRes, memo = null, routeRes = null, fromBalanceRes = null,
        toBalanceRes = null
    )

    @Test
    fun theLastView_isTheLatestFeedState_datedByTheLatestRow() = runBlocking {
        val feed = MutableSharedFlow<PlatformActivityDetailState>()
        val rows = MutableSharedFlow<Pair<org.bitcoinj.utils.ExchangeRate?, Long?>>()
        val views = java.util.Collections.synchronizedList(mutableListOf<PlatformActivityView>())
        val job = launch(start = CoroutineStart.UNDISPATCHED) { platformActivityViews(feed, rows).collect { views += it } }
        repeat(3) { yield() }
        feed.emit(PlatformActivityDetailState.Shown(detail(PENDING)))
        repeat(3) { yield() }
        feed.emit(PlatformActivityDetailState.Shown(detail(CONFIRMED)))
        repeat(3) { yield() }
        // A row update after Confirmed: republishes Confirmed (dated), never Pending.
        rows.emit(null to 500L)
        repeat(3) { yield() }
        job.cancel()

        val last = views.last().state as PlatformActivityDetailState.Shown
        assertEquals(CONFIRMED, last.detail.statusRes)
        assertEquals("dated by the row's first-seen time", 500L, last.detail.timestampMs)
        assertEquals(500L, views.last().let { (it.state as PlatformActivityDetailState.Shown).detail.timestampMs })
    }

    private companion object {
        const val PENDING = 10
        const val CONFIRMED = 20
    }
}
