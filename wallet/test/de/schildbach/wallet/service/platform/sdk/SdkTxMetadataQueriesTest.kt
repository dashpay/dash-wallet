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

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import de.schildbach.wallet.service.platform.WALLET_UTILS_ID
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.Sdk
import org.dashfoundation.dashsdk.queries.DataContractRef
import org.bitcoinj.core.Base58
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.Base64

class SdkTxMetadataQueriesTest {
    private val owner = Base58.encode(ByteArray(32) { 42 })
    private val contractId = WALLET_UTILS_ID
    private val contract = mockk<DataContractRef>(relaxed = true)
    private val sdk = mockk<Sdk> { coEvery { contracts.fetch(contractId.toString()) } returns contract }
    private val where = """[{"field":"${'$'}ownerId","operator":"=","value":"$owner"},{"field":"${'$'}updatedAt","operator":">=","value":$TIME}]"""
    private val order = """[{"field":"${'$'}updatedAt","ascending":true}]"""

    private fun id(index: Int) = Base58.encode(ByteArray(32).apply { this[lastIndex] = index.toByte() })

    private fun page(docs: List<JsonObject>): String = JsonObject().apply {
        add("documents", JsonArray().also { array -> docs.forEach { array.add(it) } })
        addProperty("total_count", docs.size)
    }.toString()

    private fun document(index: Int, ciphertext: ByteArray) = JsonObject().apply {
        addProperty("\$id", id(index).toString())
        addProperty("\$ownerId", owner)
        addProperty("\$updatedAt", TIME)
        addProperty("keyIndex", 4)
        addProperty("encryptionKeyIndex", 7)
        addProperty("encryptedMetadata", Base64.getEncoder().encodeToString(ciphertext))
    }

    @Test
    fun readsEmptyFullAndOverflowPagesWithOneTimestamp() = runBlocking {
        for (count in listOf(0, 100, 101)) {
            val expected = (1..count).map(::id)
            val fixture = (1..count).map { document(it, ByteArray(32)) }
            val cursors = mutableListOf<String?>()
            coEvery { sdk.documents.search(contract, "txMetadata", where, order, 100, startAfter = null) } answers {
                cursors.add(null)
                page(fixture.take(100))
            }
            coEvery { sdk.documents.search(contract, "txMetadata", where, order, 100, startAfter = id(100).toString()) } answers {
                cursors.add(id(100).toString())
                page(fixture.drop(100))
            }

            val result = sdk.fetchTxMetadataDocuments(contractId, owner, TIME)
            assertEquals(expected.map { it.toString() }, result.map { it.id })
            assertEquals(List(count) { TIME }, result.map { it.updatedAt })
            assertEquals(if (count < 100) listOf(null) else listOf(null, id(100).toString()), cursors)
        }
    }

    @Test
    fun unreadableLastRowStillSuppliesTheNextCursor() = runBlocking {
        val first = (1..100).map { document(it, ByteArray(33)) }
        first[98].addProperty("keyIndex", 1L shl 32)
        first.last().addProperty("encryptedMetadata", "!invalid base64!")
        val cursors = mutableListOf<String?>()
        val result = readTxMetadataPages(owner, TIME) { _, _, _, cursor ->
            cursors.add(cursor)
            if (cursor == null) page(first) else page(listOf(document(101, ByteArray(33))))
        }
        assertEquals(listOf(null, id(100).toString()), cursors)
        assertEquals(((1..98) + 101).map { id(it).toString() }, result.map { it.id })
    }

    @Test
    fun recoveredPageBoundaryRowKeepsItsPlaceAmongEqualTimestamps() = runBlocking {
        val progress = object : TxMetadataReadProgress(setOf(id(100))) {
            override fun pageFetched(count: Int, unreadable: Int, last: Boolean) = Unit
            override fun documentChecked(readable: Boolean) = Unit
            override fun retryFetched(readable: Boolean) = Unit
        }
        val first = (1..100).map { document(it, ByteArray(33)) }
        first.last().addProperty("encryptedMetadata", "!!")
        val result = readTxMetadataPages(owner, TIME, progress, fetchById = { requested ->
            assertEquals(id(100), requested)
            document(100, ByteArray(33)).toString()
        }) { _, _, _, cursor ->
            if (cursor == null) page(first) else {
                assertEquals(id(100), cursor)
                page(listOf(document(101, ByteArray(33))))
            }
        }
        assertEquals((1..101).map(::id), result.map { it.id })
        assertEquals(emptySet<String>(), progress.unreadableIds)
    }

    @Test
    fun retriesMalformedAndMissingRowsAndIsolatesFailedOrMismatchedResponses() = runBlocking {
        val ids = (1..7).map { id(it).toString() }
        val progress = object : TxMetadataReadProgress(ids.toSet()) {
            var fetched = 0
            var skipped = 0
            override fun pageFetched(count: Int, unreadable: Int, last: Boolean) {
                fetched += count
                skipped += unreadable
            }
            override fun documentChecked(readable: Boolean) {
                if (!readable) skipped++
            }
            override fun retryFetched(readable: Boolean) {
                if (readable) fetched++ else skipped++
            }
        }
        val malformed = document(2, byteArrayOf()).apply { addProperty("encryptedMetadata", "!!") }
        val stillMalformed = document(3, byteArrayOf()).apply { addProperty("keyIndex", -1) }
        val calls = mutableListOf<String>()
        val result = readTxMetadataPages(owner, TIME, progress, fetchById = { requested ->
            calls += requested
            when (requested) {
                ids[1] -> document(2, ByteArray(33)).toString()
                ids[2] -> null
                ids[3] -> throw java.io.IOException("offline")
                ids[4] -> document(99, ByteArray(33)).toString()
                ids[5] -> document(6, ByteArray(33)).apply { addProperty("\$ownerId", id(44).toString()) }.toString()
                ids[6] -> document(7, ByteArray(33)).apply { addProperty("\$updatedAt", TIME - 1) }.toString()
                else -> throw AssertionError("duplicate read")
            }
        }) { _, _, _, _ -> page(listOf(document(1, ByteArray(33)), malformed, stillMalformed)) }
        assertEquals(ids.drop(1), calls)
        assertEquals(listOf(ids.last(), ids.first(), ids[1]), result.map { it.id })
        assertEquals(ids.subList(2, 6).toSet(), progress.unreadableIds)
        // Three search rows and one additional document. Each failure counts only once.
        assertEquals(4, progress.fetched)
        assertEquals(4, progress.skipped)
        assertEquals(TIME, progress.latestPageTimestamp)
        val cancelled = kotlinx.coroutines.CancellationException("stop")
        val failed = runCatching {
            readTxMetadataPages(owner, TIME, progress, fetchById = { throw cancelled }) { _, _, _, _ -> page(emptyList()) }
        }
        assertSame(cancelled, failed.exceptionOrNull())
    }

    @Test
    fun failedSecondPageDoesNotReturnAPartialSweep() = runBlocking {
        val first = (1..100).map { document(it, ByteArray(32)) }
        coEvery { sdk.documents.search(contract, "txMetadata", where, order, 100, startAfter = null) } returns page(first)
        val failure = IllegalStateException("second page unavailable")
        coEvery { sdk.documents.search(contract, "txMetadata", where, order, 100, startAfter = id(100).toString()) } throws failure

        val result = runCatching { sdk.fetchTxMetadataDocuments(contractId, owner, TIME) }
        assertSame(failure, result.exceptionOrNull())
        verify { contract.close() }
    }

    private companion object {
        const val TIME = 1780000000000L
    }
}
