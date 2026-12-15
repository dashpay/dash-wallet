package de.schildbach.wallet.service.platform.sdk

import org.bitcoinj.core.Sha256Hash
import org.dashj.platform.contracts.wallet.TxMetadataDocument
import org.dashj.platform.dpp.util.Cbor
import org.dashj.platform.wallet.TxMetadataItem
import org.dashj.platform.wallet.WalletUtils
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The wallet-utils envelope is a clear version byte, a 16-byte IV, then padded AES-256-CBC ciphertext. */
internal fun decodeTxMetadata(envelope: ByteArray, key: ByteArray): List<TxMetadataItem> {
    val headerSize = 1 + AES_BLOCK_SIZE
    val ciphertextSize = envelope.size - headerSize
    require(envelope.size <= MAX_DOCUMENT_PAYLOAD && ciphertextSize > 0 && ciphertextSize % AES_BLOCK_SIZE == 0)
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(envelope, 1, AES_BLOCK_SIZE))
    val plaintext = cipher.doFinal(envelope, headerSize, ciphertextSize)
    try {
        val items = when (envelope[0].toInt()) {
            TxMetadataDocument.VERSION_CBOR -> Cbor.decodeList(plaintext).map { fields ->
                @Suppress("UNCHECKED_CAST")
                TxMetadataItem(fields as Map<String, Any?>)
            }
            TxMetadataDocument.VERSION_PROTOBUF ->
                WalletUtils.TxMetadataBatch.parseFrom(plaintext).itemsList.map(::TxMetadataItem)
            else -> throw IllegalArgumentException("Unknown txMetadata version")
        }
        require(items.all { it.txId.size == Sha256Hash.LENGTH }) { "Invalid txMetadata transaction ID" }
        return items
    } finally {
        plaintext.fill(0)
    }
}

private const val AES_BLOCK_SIZE = 16
private const val MAX_DOCUMENT_PAYLOAD = 4096
