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
import io.mockk.coVerifyOrder
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
@OptIn(ExperimentalCoroutinesApi::class)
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
        coEvery { boundWalletIdOrNull() } returns walletIdHex
        coEvery { heldIdentityIds(walletIdHex) } returns listOf(identityId)
        coEvery { makeKeysSignable(walletIdHex, identityId) } just Runs
        coEvery { refreshIdentity(walletIdHex, identityId) } just Runs
        coEvery { balanceCredits(identityId) } returns 1_000_000_000L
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

    // ── missing keys ─────────────────────────────────────────────────────

    private val pair = listOf(OwnKeyRole.ENCRYPTION, OwnKeyRole.DECRYPTION)

    private fun missing(keys: List<PersistedIdentityKey>, own: Set<Int> = keys.map { it.keyId }.toSet()) =
        missingKeyRoles(snapshot(keys), own)

    @Test
    fun `an identity lacks each role that no usable key of this wallet fills`() {
        assertEquals(pair, missing(legacyLayout))
        val old = legacyLayout.filter { it.keyId in setOf(0, 2) }
        assertEquals(OwnKeyRole.entries, missing(old))
        assertEquals(listOf(OwnKeyRole.CRITICAL) + pair, missing(legacyLayout, own = setOf(0, 2, 3)))
        val limited = legacyLayout.map { if (it.keyId == 1) it.copy(isLimited = true) else it }
        assertEquals("a session key", listOf(OwnKeyRole.CRITICAL) + pair, missing(limited))
        val disabled = legacyLayout.map { if (it.keyId == 3) it.copy(disabled = true) else it }
        assertEquals(listOf(OwnKeyRole.TRANSFER) + pair, missing(disabled))
        val half = legacyLayout + persisted(4, purpose = KeyPurpose.DECRYPTION, securityLevel = SecurityLevel.MEDIUM)
        assertTrue("half a pair is left alone", missing(half).isEmpty())
        assertTrue("unknown keys are no missing keys", missing(emptyList()).isEmpty())
    }

    @Test
    fun `every missing key is added in one update at the next free ids`() = runTest {
        val source = source(legacyLayout.filter { it.keyId in setOf(0, 2) })
        val added = slot<List<IdentityPubkey>>()
        coEvery { source.addIdentityKeys(walletIdHex, identityId, capture(added)) } just Runs

        assertEquals(SdkWriteResult.Broadcast(4), provisioning(source).addMissingKeys(identityId))

        assertEquals(listOf(3, 4, 5, 6), added.captured.map { it.keyId })
        assertEquals(
            listOf(KeyPurpose.AUTHENTICATION, KeyPurpose.TRANSFER, KeyPurpose.ENCRYPTION, KeyPurpose.DECRYPTION),
            added.captured.map { it.purpose }
        )
        val signing = added.captured.take(2)
        assertTrue(signing.all { it.securityLevel == SecurityLevel.CRITICAL && it.contractBounds == null })
        coVerify(exactly = 4) { source.storeIdentityPrivateKey(any(), any(), any()) }
        coVerify(exactly = 1) { source.refreshIdentity(walletIdHex, identityId) }
        coVerifyOrder {
            source.makeKeysSignable(walletIdHex, identityId)
            source.addIdentityKeys(walletIdHex, identityId, any())
        }
    }

    @Test
    fun `nothing is added without enough credits, the MASTER key or a missing key`() = runTest {
        val poor = source(legacyLayout).also { coEvery { it.balanceCredits(identityId) } returns 13_999_999L }
        val unknown = source(legacyLayout).also { coEvery { it.balanceCredits(identityId) } returns null }
        val foreign = source(
            legacyLayout.map { if (it.keyId == 0) it.copy(publicKeyData = ByteArray(33) { 0x7F }) else it }
        )
        for (source in listOf(poor, unknown, foreign)) {
            assertTrue(provisioning(source).addMissingKeys(identityId) is SdkWriteResult.NotBroadcast)
        }
        val complete = source(
            legacyLayout + persisted(4, purpose = KeyPurpose.ENCRYPTION, securityLevel = SecurityLevel.MEDIUM)
        )
        assertEquals(SdkWriteResult.Broadcast(0), provisioning(complete).addMissingKeys(identityId))
        for (source in listOf(poor, unknown, foreign, complete)) {
            coVerify(exactly = 0) { source.addIdentityKeys(any(), any(), any()) }
            coVerify(exactly = 0) { source.storeIdentityPrivateKey(any(), any(), any()) }
        }
    }

    @Test
    fun `a request that sent nothing is tried again, a finished one only after the keys change`() = runTest {
        val source = source(legacyLayout).also { coEvery { it.balanceCredits(identityId) } returns 0L }
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        val id = org.bitcoinj.core.Base58.encode(identityId)
        suspend fun requests(times: Int) = repeat(times) {
            keys.request(id)
            runCurrent()
        }
        keys.requestAll()
        runCurrent()
        requests(1)
        coVerify(exactly = 2) { source.refreshIdentity(any(), any()) }
        coEvery { source.balanceCredits(identityId) } returns 1_000_000_000L
        requests(2)
        coVerify(exactly = 3) { source.refreshIdentity(any(), any()) }
        coVerify(exactly = 1) { source.addIdentityKeys(any(), any(), any()) }
        keys.forget(identityId)
        requests(1)
        coVerify(exactly = 4) { source.refreshIdentity(any(), any()) }
    }

    @Test
    fun `keys that change during a run are looked at again`() = runTest {
        val completeLayout =
            legacyLayout + persisted(4, purpose = KeyPurpose.ENCRYPTION, securityLevel = SecurityLevel.MEDIUM)
        val source = source(completeLayout)
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        coEvery { source.identityKeySnapshot(identityId) } coAnswers {
            keys.forget(identityId)
            snapshot(completeLayout)
        } andThen snapshot(completeLayout)
        repeat(3) {
            keys.requestAll()
            runCurrent()
        }
        coVerify(exactly = 2) { source.refreshIdentity(any(), any()) }

        coEvery { source.identityKeySnapshot(identityId) } coAnswers {
            keys.forget(identityId)
            snapshot(completeLayout)
        } andThen snapshot(legacyLayout)
        keys.forget(identityId)
        assertEquals(DashPayKeyState.PRESENT, keys.state(walletIdHex, identityId))
        assertEquals(DashPayKeyState.MISSING, keys.state(walletIdHex, identityId))
    }

    @Test
    fun `an update gives way to the requests of apps, which is no failure`() = runTest {
        var isOpen = true
        var isOnItsWay: () -> Boolean = { false }
        val requests = object : AppRequests {
            override val isAnyOpen get() = isOpen
            override suspend fun isAnyOnItsWay(identityIdBase58: String) =
                isOnItsWay().also { assertEquals(id, identityIdBase58) }
            private val id = org.bitcoinj.core.Base58.encode(identityId)
        }
        val source = source(legacyLayout)
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope, appRequests = requests)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        suspend fun runAll() {
            keys.requestAll()
            runCurrent()
            keys.requestProvisioning(walletIdHex, identityId)
            runCurrent()
        }
        repeat(5) { runAll() }
        isOpen = false
        isOnItsWay = { true }
        repeat(5) { runAll() }
        isOnItsWay = { throw java.io.IOException("unreadable") }
        repeat(5) { runAll() }
        keys.request(org.bitcoinj.core.Base58.encode(identityId))
        runCurrent()
        coVerify(exactly = 0) { source.addIdentityKeys(any(), any(), any()) }

        isOnItsWay = { false }
        assertTrue("not given up", keys.requestProvisioning(walletIdHex, identityId))
        runCurrent()
        coVerify(exactly = 1) { source.addIdentityKeys(any(), any(), any()) }
    }

    @Test
    fun `the open request that waits for the keys does not stop them`() = runTest {
        val requests = object : AppRequests by AppRequests.None {
            override val isAnyOpen = true
        }
        val source = source(legacyLayout)
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope, appRequests = requests)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        keys.request(org.bitcoinj.core.Base58.encode(identityId))
        runCurrent()
        coVerify(exactly = 1) { source.addIdentityKeys(any(), any(), any()) }
    }

    @Test
    fun `a request that opens during a run stops its update and gets the keys right after it`() = runTest {
        var isOpen = false
        val requests = object : AppRequests by AppRequests.None {
            override val isAnyOpen get() = isOpen
        }
        val source = source(legacyLayout)
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope, appRequests = requests)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        var asks = false
        coEvery { source.storeIdentityPrivateKey(any(), any(), any()) } coAnswers {
            if (!isOpen) {
                isOpen = true
                if (asks) keys.request(org.bitcoinj.core.Base58.encode(identityId))
            }
        }
        keys.requestAll()
        runCurrent()
        assertTrue(isOpen)
        coVerify(exactly = 0) { source.addIdentityKeys(any(), any(), any()) }

        isOpen = false
        asks = true
        keys.requestAll()
        runCurrent()
        coVerify(exactly = 1) { source.addIdentityKeys(any(), any(), any()) }
    }

    @Test
    fun `an update that may have landed stops both ways of adding keys`() = runTest {
        val source = source(legacyLayout)
        coEvery { source.addIdentityKeys(any(), any(), any()) } throws IllegalStateException("lost")
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        keys.requestAll()
        runCurrent()
        assertFalse(keys.requestProvisioning(walletIdHex, identityId))

        val other = SdkDashPayKeyProvisioning(source, backgroundScope)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        assertTrue(other.requestProvisioning(walletIdHex, identityId))
        runCurrent()
        other.requestAll()
        runCurrent()
        coVerify(exactly = 2) { source.addIdentityKeys(any(), any(), any()) }
    }

    @Test
    fun `giving up on contact requests that sent nothing does not stop the sync from adding keys`() = runTest {
        val source = source(legacyLayout)
        val keys = SdkDashPayKeyProvisioning(source, backgroundScope)
            .also { it.ioDispatcher = StandardTestDispatcher(testScheduler) }
        coEvery { source.identityKeySnapshot(identityId) } returns null
        while (keys.requestProvisioning(walletIdHex, identityId)) runCurrent()
        coEvery { source.identityKeySnapshot(identityId) } returns snapshot(legacyLayout)
        keys.requestAll()
        runCurrent()
        coVerify(exactly = 1) { source.addIdentityKeys(any(), any(), any()) }
    }

    @Test
    fun `an SDK that cannot start does not fail the sync`() = runTest {
        val source = source(legacyLayout)
        coEvery { source.boundWalletIdOrNull() } throws IllegalStateException("no manager")
        SdkDashPayKeyProvisioning(source, backgroundScope).requestAll()
        coVerify(exactly = 0) { source.refreshIdentity(any(), any()) }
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
