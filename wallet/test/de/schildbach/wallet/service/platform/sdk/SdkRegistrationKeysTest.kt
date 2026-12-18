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

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityKeyPreview
import org.dashfoundation.dashsdk.identity.IdentityRegistration
import org.dashfoundation.dashsdk.identity.NewIdentityKey
import org.dashfoundation.dashsdk.identity.NewIdentityKeySet
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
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
        val limited = mlDsaRows[0].copy(totalBudget = 1_000)
        assertThrows(IllegalArgumentException::class.java) { encodeCommittedRegistrationRows(listOf(limited)) }
        assertThrows(IllegalArgumentException::class.java) { encodeCommittedRegistrationRows(emptyList()) }
    }

    @Test
    fun `contract-bound rows round-trip as v2, an unbound set stays v1`() {
        // From protocol version 16 Rust binds the two key exchange keys to the key exchange
        // contract's keyExchange type: before int07 the record refused them, failing every
        // registration on such a network before its lock was built.
        val contractId = ByteArray(32) { (it + 1).toByte() }
        val rows = mlDsaRows + listOf(
            mlDsaRows[0].copy(
                keyId = 3,
                keyType = KeyType.ML_KEM_768_ECDH_P384,
                purpose = KeyPurpose.DECRYPTION,
                securityLevel = SecurityLevel.MEDIUM,
                contractBounds = ContractBounds.SingleContractDocumentType(contractId, "keyExchange")
            ),
            mlDsaRows[0].copy(
                keyId = 4,
                keyType = KeyType.ML_DSA_65_ECDSA_P384,
                contractBounds = ContractBounds.SingleContract(contractId)
            ),
            mlDsaRows[0].copy(keyId = 5, contractBounds = ContractBounds.ContractGroup(contractId))
        )
        val encoded = encodeCommittedRegistrationRows(rows)
        assertTrue(encoded.startsWith("v2;"))
        assertEquals(rows, decodeCommittedRegistrationRows(encoded))
        assertTrue(encodeCommittedRegistrationRows(mlDsaRows).startsWith("v1;"))

        listOf(
            encoded.replaceFirst("v2;", "v1;"),
            encoded.replaceFirst(",d:", ",x:"),
            encoded.replaceFirst(",c:01", ",c:"),
            encoded.replaceFirst(",g:", ",g:00"),
            encoded.replace(Regex(",d:([0-9a-f]+):[0-9a-f]+"), ",d:$1:ff"),
            encoded.replace(Regex(",d:([0-9a-f]+):[0-9a-f]+"), ",d:$1")
        ).forEach { bad ->
            assertThrows("must reject: $bad", Exception::class.java) { decodeCommittedRegistrationRows(bad) }
        }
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

    // ── deriveNewRegistrationKeys (SDK 5.2.0-int07) ──────────────────────

    private val boundContract = ByteArray(32) { 9 }

    /** Rust's own keys: from protocol version 16 they end with the two key exchange keys. */
    private fun ownKeySet(takesClassicalDashPayKeys: Boolean): NewIdentityKeySet {
        val keys = mlDsaRows.map { row ->
            NewIdentityKey(
                row.keyId,
                row.keyType,
                row.purpose,
                row.securityLevel,
                row.pubkeyBytes,
                "m/9'",
                ByteArray(32) { 1 }
            )
        }
        val exchange = if (takesClassicalDashPayKeys) {
            emptyList()
        } else {
            listOf(
                NewIdentityKey(
                    keyId = 3,
                    keyType = KeyType.ML_KEM_768_ECDH_P384,
                    purpose = KeyPurpose.DECRYPTION,
                    securityLevel = SecurityLevel.MEDIUM,
                    publicKey = ByteArray(40) { 3 },
                    derivationPath = "m/9'",
                    privateKey = ByteArray(112) { 1 },
                    contractBounds = ContractBounds.SingleContractDocumentType(boundContract, "keyExchange")
                )
            )
        }
        return NewIdentityKeySet(
            identityIndex = 2,
            keys = keys + exchange,
            fundingMinimumCredits = 1_000,
            takesClassicalDashPayKeys = takesClassicalDashPayKeys
        )
    }

    private fun manager(set: NewIdentityKeySet): Pair<PlatformWalletManager, IdentityRegistration> {
        val registration = mockk<IdentityRegistration>()
        coEvery { registration.newIdentityKeys(7L, 11L, 2) } returns set
        coEvery { registration.previewRegistrationKeySet(7L, 11L, 2, any()) } answers {
            List(arg<Int>(3)) { keyId ->
                IdentityKeyPreview(2, "m/$keyId", ByteArray(33) { (0x40 + keyId).toByte() }, ByteArray(32) { 5 })
            }
        }
        val manager = mockk<PlatformWalletManager> {
            every { identityRegistration } returns registration
            every { mnemonicResolverHandle } returns 11L
        }
        return manager to registration
    }

    @Test
    fun `a network with key exchanges registers Rust's keys alone, never the classical pair`() = runBlocking {
        val set = ownKeySet(takesClassicalDashPayKeys = false)
        val expected = set.registrationRows()
        val (manager, registration) = manager(set)
        val stored = mutableListOf<String>()

        val prepared = deriveNewRegistrationKeys(manager, 7L, 2, includeDashPayKeys = true) { hex, _ -> stored += hex }

        assertEquals(expected, prepared.rows)
        assertEquals(prepared.ownRows, prepared.rows)
        assertEquals(
            ContractBounds.SingleContractDocumentType(boundContract, "keyExchange"),
            prepared.rows.last().contractBounds
        )
        assertEquals(expected.map { hexOf(it.pubkeyBytes) }, stored)
        coVerify(exactly = 0) { registration.previewRegistrationKeySet(any(), any(), any(), any()) }
    }

    @Test
    fun `a network without key exchanges still gets the classical pair after Rust's keys`() = runBlocking {
        val (manager, _) = manager(ownKeySet(takesClassicalDashPayKeys = true))

        val prepared = deriveNewRegistrationKeys(manager, 7L, 2, includeDashPayKeys = true) { _, _ -> }

        assertEquals(mlDsaRows, prepared.ownRows)
        assertEquals(listOf(0, 1, 2, 3, 4), prepared.rows.map { it.keyId })
        assertEquals(
            listOf(KeyPurpose.ENCRYPTION, KeyPurpose.DECRYPTION),
            prepared.rows.drop(mlDsaRows.size).map { it.purpose }
        )
    }
}
