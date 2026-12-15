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

package de.schildbach.wallet.service.platform

import androidx.datastore.preferences.core.stringPreferencesKey
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Sha256Hash
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.*
import org.junit.Test

class TxMetadataPublishJournalTest {
    @Test
    fun ambiguousCreateWaitsForMatchingCiphertextBeforeAcknowledgingOriginalSnapshot() = runBlocking {
        val config = mockk<DashPayConfig>(relaxed = true)
        val dao = mockk<TransactionMetadataChangeCacheDao>(relaxed = true)
        val owner = Identifier.from(ByteArray(32))
        val key = stringPreferencesKey("pending_txmetadata_create_$owner")
        val saved = slot<String>()
        coEvery { config.set(key, capture(saved)) } returns Unit
        coEvery { config.getPreservingErrors(key) } answers { saved.captured }
        fun row(id: Long, time: Long) = TransactionMetadataCacheItem(time, mockk()).also { it.id = id }
        val envelope = byteArrayOf(1, 7, 8)
        TxMetadataPublishJournal(config, owner).record(envelope, listOf(row(1, 10), row(2, 11)))
        val restarted = TxMetadataPublishJournal(config, owner)
        assertFalse(restarted.reconcile(dao) { false })
        coVerify(exactly = 0) { dao.removeSnapshot(any()) }
        coVerify(exactly = 0) { config.remove(key) }
        assertTrue(restarted.reconcile(dao) { it == Sha256Hash.of(envelope).toString() })
        coVerify(exactly = 1) { dao.removeSnapshot(mapOf(1L to 10L, 2L to 11L)) }
        coVerify(exactly = 1) { config.remove(key) }
    }
}
