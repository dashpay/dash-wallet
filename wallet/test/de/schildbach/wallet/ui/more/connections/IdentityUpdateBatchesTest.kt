package de.schildbach.wallet.ui.more.connections

import kotlinx.coroutines.test.runTest
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.*
import org.junit.Test

class IdentityUpdateBatchesTest {
    private fun key(id: Int, expiry: Long? = null, data: ByteArray = ByteArray(20) { id.toByte() }) = ConnectKey(id,
        KeyType.ECDSA_HASH160, KeyPurpose.AUTHENTICATION, SecurityLevel.HIGH, null, data, expiresAt = expiry)

    /** A mutable identity: each read returns the keys as they are now. */
    private class Keys(var keys: List<ConnectKey>) {
        fun read() = ConnectIdentity(id32(8), keys, TIME)
        fun disable(ids: List<Int>, at: Long = 1) { keys = keys.map { if (it.id in ids) it.with(disabledAt = at) else it } }
    }

    @Test fun `twelve revocations and eight fences respect both limits and refresh between batches`() = runTest {
        val current = Keys((0..11).map { key(it) })
        val batches = mutableListOf<Pair<Int, Int>>()
        var reads = 0
        updateIdentityInBatches((20..27).map { key(it) }, (0..11).toList(), read = { reads++; current.read() }) { _, add, disable ->
            batches.add(add.size to disable.size)
            current.keys = current.keys + add
            current.disable(disable)
        }
        assertEquals(listOf(6 to 10, 2 to 2), batches)
        assertTrue(reads >= 4)
        assertTrue(current.keys.filter { it.id < 12 }.all { it.disabledAt != null })
    }

    @Test fun `expired enabled authentication key is submitted and confirmed disabled`() = runTest {
        val expired = key(7, expiry = 99)
        val current = Keys(listOf(expired))
        val disable = AppConnectKeyState.revocableIds(AppConnectKeyState.inspect(listOf(expired), current.keys, 100))
        val submitted = mutableListOf<Int>()
        updateIdentityInBatches(emptyList(), disable, { current.read() }) { _, _, ids ->
            submitted.addAll(ids)
            current.disable(ids, 100)
        }
        assertEquals(listOf(7), submitted)
        assertEquals(100L, current.keys.single().disabledAt)
    }

    @Test fun `partial submission failure stops and a retry skips confirmed disables`() = runTest {
        val current = Keys((0..24).map { key(it) })
        var submissions = 0
        try {
            updateIdentityInBatches(emptyList(), (0..24).toList(), { current.read() }) { _, _, disable ->
                if (++submissions == 2) error("transport failed")
                current.disable(disable)
            }
            fail("Expected submission failure")
        } catch (error: IllegalStateException) { assertEquals("transport failed", error.message) }
        assertEquals(2, submissions)
        val retried = mutableListOf<Int>()
        updateIdentityInBatches(emptyList(), (0..24).toList(), { current.read() }) { _, _, disable ->
            retried.addAll(disable)
            current.disable(disable)
        }
        assertEquals((10..24).toList(), retried)
    }

    @Test fun `unconfirmed first batch never submits later keys`() = runTest {
        val current = Keys((0..11).map { key(it) })
        var submissions = 0
        try {
            updateIdentityInBatches(emptyList(), (0..11).toList(), { current.read() }) { _, _, _ -> submissions++ }
            fail("Expected confirmation failure")
        } catch (error: IllegalStateException) { assertTrue(error.message!!.contains("retained")) }
        assertEquals(1, submissions)
    }

    @Test fun `fence collision stops before submitting an unrelated key`() = runTest {
        val occupied = key(20, data = ByteArray(20) { 99 })
        var submissions = 0
        try {
            updateIdentityInBatches(listOf(key(20)), emptyList(), { Keys(listOf(occupied)).read() }) { _, _, _ -> submissions++ }
            fail("Expected collision")
        } catch (error: IllegalStateException) { assertTrue(error.message!!.contains("occupied")) }
        assertEquals(0, submissions)
    }
}
