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

import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pure pieces of the SDK 5.2.0-int05 registration-key plumbing. */
class SdkRegistrationKeysTest {

    private val mlDsaRows = fakeOwnKeys(count = 3, keyType = KeyType.ML_DSA_65).map { it.row() }

    @Test
    fun `committed rows round-trip, ML-DSA and ECDSA alike`() {
        val ecdsa = fakeOwnKeys().map { it.row() }
        assertEquals(mlDsaRows, decodeCommittedRegistrationRows(encodeCommittedRegistrationRows(mlDsaRows)))
        assertEquals(ecdsa, decodeCommittedRegistrationRows(encodeCommittedRegistrationRows(ecdsa)))
    }

    @Test
    fun `a committed-rows record that does not decode throws instead of reading as absent`() {
        val good = encodeCommittedRegistrationRows(mlDsaRows)
        listOf(
            "not a record",
            good.replaceFirst("v1;", "v2;"),
            good.replaceFirst(",5,", ",250,"),
            good.replaceFirst(Regex(",[0-9a-f]+(\\||$)"), ",zz$1"),
            good + "|",
            "v1;"
        ).forEach { bad ->
            assertThrows("must reject: $bad", Exception::class.java) { decodeCommittedRegistrationRows(bad) }
        }
        val duplicate = encodeCommittedRegistrationRows(listOf(mlDsaRows[0], mlDsaRows[0].copy(pubkeyBytes = ByteArray(32))))
        assertThrows(IllegalArgumentException::class.java) { decodeCommittedRegistrationRows(duplicate) }
    }

    @Test
    fun `rows the record cannot hold are refused at encode`() {
        val bounded = mlDsaRows[0].copy(
            contractBounds = ContractBounds.SingleContractDocumentType(ByteArray(32), "contactRequest")
        )
        assertThrows(IllegalArgumentException::class.java) { encodeCommittedRegistrationRows(listOf(bounded)) }
        assertThrows(IllegalArgumentException::class.java) { encodeCommittedRegistrationRows(emptyList()) }
    }

    @Test
    fun `the legacy layout is int04's role table`() {
        val rows = legacyOwnRegistrationRows(List(4) { ByteArray(33) { i -> (it + i).toByte() } })
        assertEquals(listOf(0, 1, 2, 3), rows.map { it.keyId })
        assertTrue(rows.all { it.keyType == KeyType.ECDSA_SECP256K1 && it.contractBounds == null })
        assertEquals(
            listOf(
                KeyPurpose.AUTHENTICATION to SecurityLevel.MASTER,
                KeyPurpose.AUTHENTICATION to SecurityLevel.CRITICAL,
                KeyPurpose.AUTHENTICATION to SecurityLevel.HIGH,
                KeyPurpose.TRANSFER to SecurityLevel.CRITICAL
            ),
            rows.map { it.purpose to it.securityLevel }
        )
        assertThrows(IllegalArgumentException::class.java) { legacyOwnRegistrationRows(List(6) { ByteArray(33) }) }
    }

    @Test
    fun `the DashPay pair goes right after the own rows`() {
        val pair = dashPayPairRows(mlDsaRows, List(2) { ByteArray(33) { 9 } })
        assertEquals(listOf(3, 4), pair.map { it.keyId })
        assertEquals(listOf(KeyPurpose.ENCRYPTION, KeyPurpose.DECRYPTION), pair.map { it.purpose })
    }

    @Test
    fun `funding is compared with the minimum rounded up to whole duffs`() {
        assertTrue(duffsCoverMinimumCredits(3_000_000L, 3_000_000_000L))
        assertFalse(duffsCoverMinimumCredits(3_000_000L, 3_000_000_001L))
        assertTrue(duffsCoverMinimumCredits(3_000_001L, 3_000_000_001L))
        assertTrue(duffsCoverMinimumCredits(1L, 0L))
        assertTrue(duffsCoverMinimumCredits(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun `prepared keys must start with the own rows`() {
        val own: List<IdentityPubkey> = mlDsaRows
        assertThrows(IllegalArgumentException::class.java) {
            PreparedRegistrationKeys(0, own, own.drop(1), 0L)
        }
    }
}
