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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The profile's activity list rebuilds from [contactActivityTriggers]: the cached payment rows
 * alone must start it, whatever the contacts, the dashj wallet and the refresh bus do.
 */
class ContactActivityTriggersTest {
    /** A payer without a username: observeContacts never emits. */
    private val silentContacts = MutableSharedFlow<List<String>>()
    private val silentWallet = MutableSharedFlow<Any>()
    private val silentBus = MutableSharedFlow<Unit>()

    @Test
    fun `a payer with no username still gets the cached payment rows`() = runBlocking {
        val first = withTimeout(TIMEOUT_MS) {
            contactActivityTriggers(silentContacts, silentWallet, flowOf(listOf("payment")), silentBus).first()
        }

        assertEquals(emptyList<String>(), first)
    }

    @Test
    fun `a cache change rebuilds the list while the contacts stay silent`() = runBlocking {
        val cacheRows = MutableStateFlow(listOf("payment 1"))
        val emissions = collectInto(contactActivityTriggers(silentContacts, silentWallet, cacheRows, silentBus))
        awaitSize(emissions, 1)
        cacheRows.value = listOf("payment 1", "payment 2")
        awaitSize(emissions, 2)

        assertEquals(listOf(emptyList<String>(), emptyList()), emissions.value)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `contacts merge in when they emit`() = runBlocking {
        val contacts = MutableSharedFlow<List<String>>()
        val emissions = collectInto(contactActivityTriggers(contacts, silentWallet, flowOf(listOf("payment")), silentBus))
        awaitSize(emissions, 1)
        contacts.emit(listOf("bob"))
        awaitSize(emissions, 2)

        assertEquals(listOf(emptyList(), listOf("bob")), emissions.value)
        coroutineContext.cancelChildren()
    }

    @Test
    fun `no cached rows yet means no list yet`() = runBlocking {
        // The cache query is the one source not seeded: it answers on subscription, and until it
        // does there is nothing to show.
        val emissions = contactActivityTriggers(flowOf(listOf("bob")), emptyFlow<Any>(), emptyFlow<Any>(), emptyFlow())
            .toList()

        assertEquals(emptyList<List<String>>(), emissions)
    }

    private fun CoroutineScope.collectInto(flow: Flow<List<String>>): MutableStateFlow<List<List<String>>> {
        val emissions = MutableStateFlow<List<List<String>>>(emptyList())
        launch(Dispatchers.Default) { flow.collect { value -> emissions.update { it + listOf(value) } } }
        return emissions
    }

    private suspend fun awaitSize(emissions: MutableStateFlow<List<List<String>>>, size: Int) {
        withTimeout(TIMEOUT_MS) { emissions.first { it.size >= size } }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
