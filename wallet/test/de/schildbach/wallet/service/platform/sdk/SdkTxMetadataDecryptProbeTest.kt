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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SdkTxMetadataDecryptProbeTest {
    @Test
    fun onlyACompleteNonemptyReadProvesDecryption() = runBlocking {
        assertEquals("not run: no wallet identity", SdkTxMetadataDecryptProbe { null }.runProof())
        assertEquals("decoded=0 unreadable=0 verdict=FAILED", SdkTxMetadataDecryptProbe { 0 }.runProof())
        assertEquals("decoded=101 unreadable=0 verdict=PROVEN", SdkTxMetadataDecryptProbe { 101 }.runProof())
        val mixed = SdkTxMetadataDecryptProbe { progress ->
            progress.unreadableIds.add("private-document")
            100
        }
        assertEquals("decoded=100 unreadable=1 verdict=PARTIAL", mixed.runProof())
    }

    @Test
    fun failureDoesNotExposeSdkInputOrCancelSilently() {
        val failed = SdkTxMetadataDecryptProbe { throw IllegalArgumentException("private input") }
        assertEquals("SDK fetch failed (IllegalArgumentException)", runBlocking { failed.runProof() })
        assertThrows(CancellationException::class.java) {
            runBlocking { SdkTxMetadataDecryptProbe { throw CancellationException() }.runProof() }
        }
    }
}
