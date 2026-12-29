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

import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.RegistrationKeys
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The DashPay key retrofit against SDK 5.2.0-int05 key sets: the pair goes at
 * the identity's own key count (4 / 5 for every identity registered before
 * int05, whatever Rust picked for a later one), each existing key is proved by
 * its own key type, and an identity that already holds a pair is never given
 * a second one.
 */
class SdkDashPayKeyProvisioningTest {

    private val walletIdHex = "aa".repeat(32)
    private val identityId = ByteArray(32) { 7 }

    /** The data the fake derive returns for a key, so persisted rows can match or not. */
    private fun data(keyType: KeyType, keyIndex: Int): ByteArray =
        ByteArray(if (keyType == KeyType.ECDSA_SECP256K1) 33 else 32) { (keyType.ffiValue * 16 + keyIndex).toByte() }

    private fun persisted(
        keyId: Int,
        keyType: KeyType = KeyType.ECDSA_SECP256K1,
        purpose: KeyPurpose = KeyPurpose.AUTHENTICATION,
        securityLevel: SecurityLevel = SecurityLevel.HIGH,
        disabled: Boolean = false,
        data: ByteArray = data(keyType, keyId)
    ) = PersistedIdentityKey(
        keyId = keyId,
        purposeRaw = purpose.ffiValue.toString(),
        keyTypeRaw = keyType.ffiValue.toString(),
        securityLevelRaw = securityLevel.ffiValue.toString(),
        disabled = disabled,
        publicKeyData = data
    )

    /** The four-key layout every identity registered before int05 carries. */
    private val legacyLayout = listOf(
        persisted(0, securityLevel = SecurityLevel.MASTER),
        persisted(1, securityLevel = SecurityLevel.CRITICAL),
        persisted(2, securityLevel = SecurityLevel.HIGH),
        persisted(3, purpose = KeyPurpose.TRANSFER, securityLevel = SecurityLevel.CRITICAL)
    )

    /** A post-quantum own set Rust might pick from int05: three ML-DSA-65 keys. */
    private val mlDsaLayout = listOf(
        persisted(0, keyType = KeyType.ML_DSA_65, securityLevel = SecurityLevel.MASTER),
        persisted(1, keyType = KeyType.ML_DSA_65, securityLevel = SecurityLevel.CRITICAL),
        persisted(2, keyType = KeyType.ML_DSA_65, purpose = KeyPurpose.TRANSFER, securityLevel = SecurityLevel.CRITICAL)
    )

    private fun snapshot(keys: List<PersistedIdentityKey>) = IdentityKeySnapshot(identityIndex = 0, keys = keys)

    private val derived = mutableListOf<Pair<KeyType, Int>>()

    private fun source(keys: List<PersistedIdentityKey>) = mockk<DashPayKeyProvisionSource> {
        coEvery { identityKeySnapshot(identityId) } returns snapshot(keys)
        coEvery { deriveIdentityKeyPair(walletIdHex, any(), 0, any()) } answers {
            val keyType = secondArg<KeyType>()
            val keyIndex = arg<Int>(3)
            derived += keyType to keyIndex
            ByteArray(32) { 1 } to data(keyType, keyIndex)
        }
        coEvery { storeIdentityPrivateKey(walletIdHex, any(), any()) } just Runs
        coEvery { addIdentityKeys(walletIdHex, identityId, any()) } just Runs
    }

    private fun provisioning(source: DashPayKeyProvisionSource) =
        SdkDashPayKeyProvisioning(source = source, executorScope = null)

    // ── classifyDashPayKeyState ──────────────────────────────────────────

    @Test
    fun `the pre-int05 four-key layout without an encryption key is MISSING`() {
        assertEquals(DashPayKeyState.MISSING, classifyDashPayKeyState(snapshot(legacyLayout)))
    }

    @Test
    fun `an int05 own set of any size and type without an encryption key is MISSING`() {
        assertEquals(DashPayKeyState.MISSING, classifyDashPayKeyState(snapshot(mlDsaLayout)))
    }

    @Test
    fun `an enabled ECDSA encryption key at any key id is PRESENT`() {
        val keys = mlDsaLayout + persisted(3, purpose = KeyPurpose.ENCRYPTION, securityLevel = SecurityLevel.MEDIUM) +
            persisted(4, purpose = KeyPurpose.DECRYPTION, securityLevel = SecurityLevel.MEDIUM)
        assertEquals(DashPayKeyState.PRESENT, classifyDashPayKeyState(snapshot(keys)))
        val legacyWithPair = legacyLayout +
            persisted(4, purpose = KeyPurpose.ENCRYPTION, securityLevel = SecurityLevel.MEDIUM) +
            persisted(5, purpose = KeyPurpose.DECRYPTION, securityLevel = SecurityLevel.MEDIUM)
        assertEquals(DashPayKeyState.PRESENT, classifyDashPayKeyState(snapshot(legacyWithPair)))
    }

    @Test
    fun `an enabled ECDSA decryption key without an encryption key is UNKNOWN, never given a second pair`() {
        val keys = legacyLayout +
            persisted(4, purpose = KeyPurpose.ENCRYPTION, securityLevel = SecurityLevel.MEDIUM, disabled = true) +
            persisted(5, purpose = KeyPurpose.DECRYPTION, securityLevel = SecurityLevel.MEDIUM)
        assertEquals(DashPayKeyState.UNKNOWN, classifyDashPayKeyState(snapshot(keys)))
    }

    @Test
    fun `non-contiguous key ids, an unknown key type and no rows are UNKNOWN`() {
        assertEquals(DashPayKeyState.UNKNOWN, classifyDashPayKeyState(snapshot(legacyLayout.filter { it.keyId != 2 })))
        assertEquals(
            DashPayKeyState.UNKNOWN,
            classifyDashPayKeyState(snapshot(legacyLayout.dropLast(1) + legacyLayout.last().copy(keyTypeRaw = "250")))
        )
        assertEquals(DashPayKeyState.UNKNOWN, classifyDashPayKeyState(snapshot(emptyList())))
        assertEquals(DashPayKeyState.UNKNOWN, classifyDashPayKeyState(null))
    }

    // ── provision ────────────────────────────────────────────────────────

    @Test
    fun `an old-layout identity gets the pair at key ids 4 and 5`() = runTest {
        val source = source(legacyLayout)
        val added = slot<List<IdentityPubkey>>()
        coEvery { source.addIdentityKeys(walletIdHex, identityId, capture(added)) } just Runs

        val result = provisioning(source).provision(walletIdHex, identityId)

        assertEquals(SdkWriteResult.Broadcast(2), result)
        assertPair(added.captured, firstKeyId = 4)
        // Each existing key proved in its own (ECDSA) tree, then the pair at 4 / 5.
        assertEquals((0..5).map { KeyType.ECDSA_SECP256K1 to it }, derived)
        coVerify(exactly = 1) { source.storeIdentityPrivateKey(walletIdHex, hexOf(data(KeyType.ECDSA_SECP256K1, 4)), any()) }
        coVerify(exactly = 1) { source.storeIdentityPrivateKey(walletIdHex, hexOf(data(KeyType.ECDSA_SECP256K1, 5)), any()) }
        coVerify(exactly = 2) { source.storeIdentityPrivateKey(any(), any(), any()) }
    }

    @Test
    fun `an int05 identity gets the pair at its own key count, its keys proved by their own type`() = runTest {
        val source = source(mlDsaLayout)
        val added = slot<List<IdentityPubkey>>()
        coEvery { source.addIdentityKeys(walletIdHex, identityId, capture(added)) } just Runs

        val result = provisioning(source).provision(walletIdHex, identityId)

        assertEquals(SdkWriteResult.Broadcast(2), result)
        assertPair(added.captured, firstKeyId = 3)
        assertEquals(
            (0..2).map { KeyType.ML_DSA_65 to it } + listOf(KeyType.ECDSA_SECP256K1 to 3, KeyType.ECDSA_SECP256K1 to 4),
            derived
        )
    }

    @Test
    fun `an identity that already holds a pair is satisfied without a transition`() = runTest {
        val keys = legacyLayout +
            persisted(4, purpose = KeyPurpose.ENCRYPTION, securityLevel = SecurityLevel.MEDIUM) +
            persisted(5, purpose = KeyPurpose.DECRYPTION, securityLevel = SecurityLevel.MEDIUM)
        val source = source(keys)

        val result = provisioning(source).provision(walletIdHex, identityId)

        assertEquals(SdkWriteResult.Broadcast(0), result)
        coVerify(exactly = 0) { source.addIdentityKeys(any(), any(), any()) }
        coVerify(exactly = 0) { source.storeIdentityPrivateKey(any(), any(), any()) }
    }

    @Test
    fun `a slot that does not reproduce an existing key adds nothing`() = runTest {
        val foreign = legacyLayout.dropLast(1) + legacyLayout.last().copy(publicKeyData = ByteArray(33) { 0x7F })
        val source = source(foreign)

        val result = provisioning(source).provision(walletIdHex, identityId)

        assertTrue("must be NotBroadcast, got $result", result is SdkWriteResult.NotBroadcast)
        coVerify(exactly = 0) { source.addIdentityKeys(any(), any(), any()) }
        coVerify(exactly = 0) { source.storeIdentityPrivateKey(any(), any(), any()) }
    }

    // ── Runs started by a contact request ────────────────────────────────

    @Test
    fun `a run that submitted nothing never stops the next one, however many failed before`() = runTest {
        // A device locked through several contact requests: each run fails while deriving, before
        // anything is submitted. A contact request has no dashj path, so an identity that
        // stopped trying could not send one for the rest of the process.
        var locked = true
        val source = source(legacyLayout)
        coEvery { source.deriveIdentityKeyPair(walletIdHex, any(), 0, any()) } answers {
            if (locked) throw IllegalStateException("device locked")
            val keyType = secondArg<KeyType>()
            ByteArray(32) { 1 } to data(keyType, arg<Int>(3))
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provisioning = SdkDashPayKeyProvisioning(source = source, executorScope = CoroutineScope(dispatcher))
        provisioning.ioDispatcher = dispatcher

        repeat(6) { attempt ->
            assertTrue("run ${attempt + 1} must start", provisioning.requestProvisioning(walletIdHex, identityId))
            advanceUntilIdle()
            assertEquals(DashPayKeyState.MISSING, provisioning.state(walletIdHex, identityId))
        }
        coVerify(exactly = 0) { source.addIdentityKeys(any(), any(), any()) }

        locked = false
        assertTrue(provisioning.requestProvisioning(walletIdHex, identityId))
        advanceUntilIdle()

        coVerify(exactly = 1) { source.addIdentityKeys(walletIdHex, identityId, any()) }
        assertEquals(DashPayKeyState.PRESENT, provisioning.state(walletIdHex, identityId))
    }

    @Test
    fun `a run whose update may have been submitted is not started again in this process`() = runTest {
        // A second update with the same key ids would be refused on chain after paying its fee.
        val source = source(legacyLayout)
        coEvery { source.addIdentityKeys(walletIdHex, identityId, any()) } throws
            DashSdkError.NetworkError("dapi unreachable")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val provisioning = SdkDashPayKeyProvisioning(source = source, executorScope = CoroutineScope(dispatcher))
        provisioning.ioDispatcher = dispatcher

        assertTrue(provisioning.requestProvisioning(walletIdHex, identityId))
        advanceUntilIdle()

        assertFalse(provisioning.requestProvisioning(walletIdHex, identityId))
        advanceUntilIdle()
        coVerify(exactly = 1) { source.addIdentityKeys(any(), any(), any()) }
        assertEquals(DashPayKeyState.UNKNOWN, provisioning.state(walletIdHex, identityId))
    }

    private fun assertPair(rows: List<IdentityPubkey>, firstKeyId: Int) {
        assertEquals(listOf(firstKeyId, firstKeyId + 1), rows.map { it.keyId })
        assertEquals(listOf(KeyPurpose.ENCRYPTION, KeyPurpose.DECRYPTION), rows.map { it.purpose })
        assertTrue(rows.all { it.keyType == KeyType.ECDSA_SECP256K1 && it.securityLevel == SecurityLevel.MEDIUM })
        rows.forEach { row ->
            val bounds = row.contractBounds as ContractBounds.SingleContractDocumentType
            assertTrue(bounds.contractId.contentEquals(RegistrationKeys.DASHPAY_CONTRACT_ID))
            assertEquals(RegistrationKeys.DASHPAY_CONTACT_REQUEST_DOCUMENT_TYPE, bounds.documentTypeName)
            assertTrue(row.pubkeyBytes.contentEquals(data(KeyType.ECDSA_SECP256K1, row.keyId)))
        }
    }
}
