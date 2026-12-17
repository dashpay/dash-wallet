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

import de.schildbach.wallet.service.platform.IdentityRepository
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import javax.inject.Inject

/** Read-only diagnostic. Run the same paged query, key derivation and decoder as restore. */
class SdkTxMetadataDecryptProbe internal constructor(
    private val read: suspend (TxMetadataReadProgress) -> Int?
) {
    @Inject
    constructor(identities: IdentityRepository, queries: SdkTxMetadataQueries) : this({ progress ->
        identities.blockchainIdentity?.let { identity ->
            queries.fetch(identity.uniqueIdentifier, identity.index, 0L, progress).size
        }
    })

    suspend fun runProof(): String {
        val progress = object : TxMetadataReadProgress(emptySet()) {
            override fun pageFetched(count: Int, unreadable: Int, last: Boolean) = Unit
            override fun documentChecked(readable: Boolean) = Unit
            override fun retryFetched(readable: Boolean) = Unit
        }
        val summary = try {
            val decoded = read(progress) ?: return "not run: no wallet identity"
            val skipped = progress.unreadableIds.size
            val verdict = when {
                decoded == 0 -> "FAILED"
                skipped > 0 -> "PARTIAL"
                else -> "PROVEN"
            }
            "decoded=$decoded unreadable=$skipped verdict=$verdict"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // SDK errors may contain input or decrypted payloads, including in nested causes.
            "SDK fetch failed (" + e.javaClass.simpleName + ")"
        }
        LoggerFactory.getLogger("TxMetaDecryptProof").info(summary)
        return summary
    }
}
