package org.dash.wallet.txmetadata

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class TxMetadataCodecTest {
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val id = ByteArray(32) { it.toByte() }

    // Handcrafted wire samples are independent of the generated message builders.
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun envelope(version: Byte, payload: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        return byteArrayOf(version) + cipher.iv + cipher.doFinal(payload)
    }

    @Test
    fun cborUsesLegacyIntegerWidthsAndWireOrder() {
        // [{txId: bytes(32), timestamp: 2^31, memo: "", index: 0}]
        val prefix = bytes("81a464747849645820") + id + bytes("6974696d657374616d70")
        val suffix = bytes("646d656d6f6065696e64657800")
        fun item(value: String) = decodeTxMetadata(envelope(0, prefix + bytes(value) + suffix), key).single()
        val decoded = item("1a80000000")
        assertArrayEquals(id, decoded.txId)
        assertEquals(2147483648L, decoded.timestamp)
        assertEquals("", decoded.memo)
        assertEquals(0, decoded.index)
        assertNull(item("1a7fffffff").timestamp)
        assertNull(item("00").timestamp)
    }

    @Test
    fun protobufDistinguishesMissingFromExplicitDefaultsAndSkipsUnknownFields() {
        // First item only has a txId. Second adds timestamp 0, empty memo, index 0 and unknown field 20.
        val raw = bytes("0a220a20") + id + bytes("0a2c0a20") + id + bytes("10001a00980100a00101")
        val (empty, defaults) = decodeTxMetadata(envelope(1, raw), key)
        assertArrayEquals(id, empty.txId)
        assertNull(empty.timestamp)
        assertNull(empty.memo)
        assertNull(empty.index)
        assertFalse(empty.isNotEmpty())
        assertTrue(defaults.isNotEmpty())
        assertEquals(0L, defaults.timestamp)
        assertEquals("", defaults.memo)
        assertEquals(0, defaults.index)
        assertEquals("TxMetadataItem(redacted)", defaults.toString())
        val batch = txMetadataBatches(listOf(empty, defaults)).single()
        assertArrayEquals(bytes("0a220a20") + id + bytes("0a290a20") + id + bytes("10001a00980100"), batch.toByteArray())
    }

    @Test
    fun malformedItemsNeverReturnAPartialBatch() {
        val good = bytes("0a220a20") + id
        val invalid = listOf(
            envelope(2, good), envelope(1, good + bytes("0a030a0101")),
            envelope(0, bytes("82a164747849645820") + id + bytes("a0")),
            envelope(0, bytes("a0")), ByteArray(16), ByteArray(4097), envelope(1, good).dropLast(1).toByteArray()
        )
        invalid.forEach { assertThrows(Exception::class.java) { decodeTxMetadata(it, key) } }
    }

    @Test
    fun freshIvAndMaximumSizeRoundTrip() {
        val item = TxMetadataItem(id, timestamp = null, memo = "x".repeat(4023))
        val batch = txMetadataBatches(listOf(item)).single()
        val first = encryptTxMetadata(batch, key)
        val second = encryptTxMetadata(batch, key)
        assertEquals(4081, first.size)
        assertFalse(first.copyOfRange(1, 17).contentEquals(second.copyOfRange(1, 17)))
        assertEquals(item.toProtobuf(), decodeTxMetadata(second, key).single().toProtobuf())
    }
}
