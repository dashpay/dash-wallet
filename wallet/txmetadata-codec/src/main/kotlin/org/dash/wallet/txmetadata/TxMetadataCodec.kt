package org.dash.wallet.txmetadata

import com.google.protobuf.CodedOutputStream
import org.dash.wallet.txmetadata.wire.TxMetadataWire.TxMetadataBatch
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val VERSION_CBOR: Byte = 0
private const val VERSION_PROTOBUF: Byte = 1
private const val TX_ID_BYTES = 32

// A 4063-byte protobuf pads to 4064 bytes. The next block would overflow the
// contract's 4096-byte limit once the clear version and 16-byte IV are added.
private const val MAX_PROTOBUF_BYTES = 4063

fun txMetadataBatches(items: List<TxMetadataItem>): List<TxMetadataBatch> = buildList {
    var batch = TxMetadataBatch.newBuilder()
    var size = 0
    for (item in items) {
        require(item.txId.size == TX_ID_BYTES)
        val proto = item.toProtobuf()
        val bytes = CodedOutputStream.computeMessageSize(TxMetadataBatch.ITEMS_FIELD_NUMBER, proto)
        require(bytes <= MAX_PROTOBUF_BYTES) { "A txMetadata item exceeds the document size limit" }
        if (size + bytes > MAX_PROTOBUF_BYTES) {
            add(batch.build())
            batch = TxMetadataBatch.newBuilder()
            size = 0
        }
        batch.addItems(proto)
        size += bytes
    }
    if (size > 0) add(batch.build())
}

fun encryptTxMetadata(batch: TxMetadataBatch, key: ByteArray): ByteArray {
    require(key.size == 32 && batch.serializedSize <= MAX_PROTOBUF_BYTES)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    val plaintext = batch.toByteArray()
    return try {
        byteArrayOf(VERSION_PROTOBUF) + cipher.iv + cipher.doFinal(plaintext)
    } finally {
        plaintext.fill(0)
    }
}

/** The wallet-utils envelope is a clear version byte, a 16-byte IV, then padded AES-256-CBC ciphertext. */
fun decodeTxMetadata(envelope: ByteArray, key: ByteArray): List<TxMetadataItem> {
    require(key.size == 32)
    val headerSize = 1 + AES_BLOCK_SIZE
    val ciphertextSize = envelope.size - headerSize
    require(envelope.size <= MAX_DOCUMENT_PAYLOAD && ciphertextSize > 0 && ciphertextSize % AES_BLOCK_SIZE == 0)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(envelope, 1, AES_BLOCK_SIZE))
    val plaintext = cipher.doFinal(envelope, headerSize, ciphertextSize)
    try {
        val items = when (envelope[0]) {
            VERSION_CBOR -> decodeCborItems(plaintext)
            VERSION_PROTOBUF -> TxMetadataBatch.parseFrom(plaintext).itemsList.map { it.toMetadataItem() }
            else -> throw IllegalArgumentException("Unknown txMetadata version")
        }
        require(items.all { it.txId.size == TX_ID_BYTES }) { "Invalid txMetadata transaction ID" }
        return items
    } finally {
        plaintext.fill(0)
    }
}

private const val AES_BLOCK_SIZE = 16
private const val MAX_DOCUMENT_PAYLOAD = 4096
