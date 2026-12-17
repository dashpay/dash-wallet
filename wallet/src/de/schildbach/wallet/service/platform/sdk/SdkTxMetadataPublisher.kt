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

import com.google.protobuf.CodedOutputStream
import de.schildbach.wallet_test.BuildConfig
import de.schildbach.wallet.service.platform.SystemContractIds
import de.schildbach.wallet.service.platform.checkTxMetadataPublishActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.errors.PaymentDelivery
import org.dashfoundation.dashsdk.security.MnemonicResolverAndPersister
import org.dashj.platform.dashpay.BlockchainIdentity
import org.dashj.platform.dpp.identifier.Identifier
import org.dashj.platform.sdk.Purpose
import org.dashj.platform.sdk.SecurityLevel
import org.dashj.platform.wallet.TxMetadataItem
import org.dashj.platform.wallet.WalletUtils.TxMetadataBatch
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject

// A 4063-byte protobuf pads to 4064 bytes. The next block would overflow the
// contract's 4096-byte limit once the clear version and 16-byte IV are added.
private const val MAX_PROTOBUF_BYTES = 4063

internal fun txMetadataBatches(items: List<TxMetadataItem>): List<TxMetadataBatch> = buildList {
    var batch = TxMetadataBatch.newBuilder()
    var size = 0
    for (item in items) {
        require(item.txId.size == 32)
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

internal fun encryptTxMetadata(batch: TxMetadataBatch, key: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    val plaintext = batch.toByteArray()
    return try {
        byteArrayOf(1) + cipher.iv + cipher.doFinal(plaintext)
    } finally {
        plaintext.fill(0)
    }
}

internal fun txMetadataProperties(keyIndex: Int, index: Int, envelope: ByteArray): JSONObject =
    JSONObject().put("keyIndex", keyIndex).put("encryptionKeyIndex", index)
        .put("encryptedMetadata", Utils.HEX.encode(envelope))

internal class TxMetadataAwaitingConfirmation(cause: Throwable? = null) :
    Exception("Previous txMetadata submission is awaiting Platform confirmation", cause)

internal class TxMetadataCreateRetry(cause: DashSdkError) : Exception("txMetadata create was not sent", cause)

// In this binary Rust loads the contract before building, signing or putting the document.
// Both that read and a failed put use InvalidIdentityData (Generic/99, MAYBE_SENT).
// The outer stage is assigned by the native caller. A put, even with the same nested
// diagnostic, starts with "Failed to put document to platform". Revalidate on SDK upgrades.
internal fun DashSdkError.isRetryableUnsentCreate(
    contract: Identifier, sdkVersion: String = BuildConfig.DASH_SDK_VERSION
): Boolean {
    if (delivery == PaymentDelivery.NOT_SENT) return isRetryable
    if (sdkVersion != "5.2.0-int05-20261214.014846-1" || delivery == PaymentDelivery.LOCK_HELD) return false
    return this is DashSdkError.PlatformWallet.Generic && nativeCode == PWFFI_ERROR_UNKNOWN &&
        message.orEmpty().startsWith(
            "Invalid identity data: Failed to fetch contract $contract for document create: Dapi client error: transport error:"
        )
}

class SdkTxMetadataPublisher @Inject constructor(
    private val service: DashSdkService,
    private val contractIds: SystemContractIds
) {
    internal suspend fun hasPublished(owner: Identifier, ciphertextHash: String): Boolean {
        val manager = service.startedWalletManager()
        val contract = checkNotNull(contractIds.contractId(SystemContractIds.WALLET_UTILS))
        return manager.sdk.fetchTxMetadataDocuments(contract, owner, 0)
            .any { Sha256Hash.of(it.encryptedMetadata).toString() == ciphertextHash }
    }

    internal suspend fun publish(
        identity: BlockchainIdentity,
        items: List<TxMetadataItem>,
        shouldStop: () -> Boolean,
        beforeSubmit: suspend (IntRange, ByteArray) -> Unit = { _, _ -> },
        onNotSent: suspend () -> Unit = {},
        onConfirmed: suspend (documentId: Identifier, itemRange: IntRange) -> Unit
    ) = withContext(Dispatchers.IO) {
        val batches = txMetadataBatches(items)
        if (batches.isEmpty()) return@withContext
        checkTxMetadataPublishActive(shouldStop)
        val owner = identity.uniqueIdentifier
        val keys = checkNotNull(identity.identity)
        val keyIndex = (keys.getFirstPublicKey(Purpose.ENCRYPTION, SecurityLevel.MEDIUM)
            ?: keys.getFirstPublicKey(Purpose.AUTHENTICATION, SecurityLevel.HIGH)
            ?: error("No txMetadata derivation slot for identity")).id
        val manager = service.startedWalletManager()
        val wallet = checkNotNull(manager.wallets.value.values.singleOrNull()) { "No single SDK wallet is bound" }
        check(service.isIdentityManaged(wallet.walletIdHex, owner.toBuffer())) { "SDK wallet does not manage this identity" }
        val contract = checkNotNull(contractIds.contractId(SystemContractIds.WALLET_UTILS))
        val used = manager.sdk.fetchTxMetadataDocuments(contract, owner, 0)
            .filter { it.keyIndex == keyIndex }.mapTo(mutableSetOf()) { it.encryptionKeyIndex }
        val random = SecureRandom()
        val storage = checkNotNull(service.walletStorageOrNull())
        MnemonicResolverAndPersister(storage).use { resolver ->
            var offset = 0
            for (batch in batches) {
                checkTxMetadataPublishActive(shouldStop)
                var index: Int
                do { index = random.nextInt(Int.MAX_VALUE) } while (!used.add(index))
                val envelope = SdkTxMetadataKeys.withKey(resolver, wallet.walletId, manager.network, identity.index, keyIndex, index) { key ->
                    encryptTxMetadata(batch, key)
                }
                val properties = txMetadataProperties(keyIndex, index, envelope)
                checkTxMetadataPublishActive(shouldStop)
                val end = offset + batch.itemsCount
                val range = offset until end
                // Finish the current handoff and receipt together. Cancellation is observed before the next create.
                withContext(NonCancellable) {
                    beforeSubmit(range, envelope)
                    val json = try {
                        manager.documentTransactions.create(
                            wallet.handle, owner.toBuffer(), contract.toBuffer(), "txMetadata",
                            properties.toString(), manager.signerHandle
                        )
                    } catch (e: DashSdkError) {
                        val retryUnsent = e.isRetryableUnsentCreate(contract)
                        LoggerFactory.getLogger(SdkTxMetadataPublisher::class.java).info(
                            "txMetadata create failed: delivery={} nativeCode={} retryUnsent={}",
                            e.delivery, (e as? DashSdkError.PlatformWallet.Generic)?.nativeCode, retryUnsent
                        )
                        if (retryUnsent) {
                            onNotSent()
                            throw TxMetadataCreateRetry(e)
                        }
                        if (e.delivery == PaymentDelivery.MAYBE_SENT) throw TxMetadataAwaitingConfirmation(e)
                        if (e.delivery == PaymentDelivery.NOT_SENT) onNotSent()
                        throw e
                    }
                    val confirmed = JSONObject(json)
                    check(confirmed.getLong("\$revision") == 1L && confirmed.getString("\$ownerId") == owner.toString())
                    onConfirmed(Identifier.from(confirmed.getString("\$id")), range)
                }
                offset = end
            }
        }
    }
}
