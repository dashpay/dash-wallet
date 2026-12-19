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

import de.schildbach.wallet_test.BuildConfig
import de.schildbach.wallet.service.platform.WALLET_UTILS_ID
import de.schildbach.wallet.service.platform.checkTxMetadataPublishActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Utils
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.errors.PaymentDelivery
import org.dashfoundation.dashsdk.security.MnemonicResolverAndPersister
import org.dash.wallet.txmetadata.TxMetadataItem
import org.dash.wallet.txmetadata.encryptTxMetadata
import org.dash.wallet.txmetadata.txMetadataBatches
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.security.SecureRandom
import javax.inject.Inject

internal fun txMetadataProperties(keyIndex: Int, index: Int, envelope: ByteArray): JSONObject =
    JSONObject().put("keyIndex", keyIndex).put("encryptionKeyIndex", index)
        .put("encryptedMetadata", Utils.HEX.encode(envelope))

internal class TxMetadataAwaitingConfirmation(cause: Throwable? = null) :
    Exception("Previous txMetadata submission is awaiting Platform confirmation", cause)

internal class TxMetadataCreateRetry(cause: DashSdkError) : Exception("txMetadata create was not sent", cause)

// In these verified binaries Rust loads the contract before building, signing or putting the document.
// Both that read and a failed put use InvalidIdentityData (Generic/99, MAYBE_SENT).
// The outer stage is assigned by the native caller. A put, even with the same nested
// diagnostic, starts with "Failed to put document to platform". Revalidate on SDK upgrades.
internal fun DashSdkError.isRetryableUnsentCreate(
    contract: String, sdkVersion: String = BuildConfig.DASH_SDK_VERSION
): Boolean {
    if (delivery == PaymentDelivery.NOT_SENT) return isRetryable
    if (delivery == PaymentDelivery.LOCK_HELD || this !is DashSdkError.PlatformWallet.Generic ||
        nativeCode != PWFFI_ERROR_UNKNOWN) return false
    if (sdkVersion != "5.2.0-int05-20261214.014846-1" && sdkVersion != "5.2.0-int06-20261217.040426-1") return false
    // Only the outer stage proves this is unsent. A deadline or exhausted address list on
    // its own can also occur after broadcast, and must leave the journal intact.
    return message.orEmpty().startsWith("Invalid identity data: Failed to fetch contract $contract for document create: ")
}

class SdkTxMetadataPublisher @Inject constructor(
    private val service: DashSdkService
) {
    internal suspend fun hasPublished(owner: String, ciphertextHash: String): Boolean {
        val manager = service.startedWalletManager()
        val contract = WALLET_UTILS_ID
        return manager.sdk.fetchTxMetadataDocuments(contract, owner, 0)
            .any { Sha256Hash.of(it.encryptedMetadata).toString() == ciphertextHash }
    }

    internal suspend fun publish(
        owner: String,
        items: List<TxMetadataItem>,
        shouldStop: () -> Boolean,
        beforeSubmit: suspend (IntRange, ByteArray) -> Unit = { _, _ -> },
        onNotSent: suspend () -> Unit = {},
        onConfirmed: suspend (documentId: String, itemRange: IntRange) -> Unit
    ) = withContext(Dispatchers.IO) {
        val batches = txMetadataBatches(items)
        if (batches.isEmpty()) return@withContext
        checkTxMetadataPublishActive(shouldStop)
        val manager = service.startedWalletManager()
        val wallet = checkNotNull(manager.wallets.value.values.singleOrNull()) { "No single SDK wallet is bound" }
        val identity = wallet.txMetadataIdentity(owner)
        val keyIndex = service.txMetadataRootIndex(identity)
        val contract = WALLET_UTILS_ID
        val contractBytes = txMetadataIdBytes(contract)
        val history = try {
            manager.sdk.fetchTxMetadataDocuments(contract, owner, 0)
        } catch (e: DashSdkError) {
            // This read precedes every create and journal write in this call.
            if (!e.isRetryable) throw e
            LoggerFactory.getLogger(SdkTxMetadataPublisher::class.java).info(
                "txMetadata owner history unavailable before create, retryUnsent=true"
            )
            throw TxMetadataCreateRetry(e)
        }
        val used = history.filter { it.keyIndex == keyIndex }.mapTo(mutableSetOf()) { it.encryptionKeyIndex }
        val random = SecureRandom()
        val storage = checkNotNull(service.walletStorageOrNull())
        MnemonicResolverAndPersister(storage).use { resolver ->
            var offset = 0
            for (batch in batches) {
                checkTxMetadataPublishActive(shouldStop)
                var index: Int
                do { index = random.nextInt(Int.MAX_VALUE) } while (!used.add(index))
                val envelope = SdkTxMetadataKeys.withKey(resolver, wallet.walletId, manager.network, identity.registrationIndex, keyIndex, index) { key ->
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
                            wallet.handle, identity.identityId, contractBytes, "txMetadata",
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
                    check(confirmed.getLong("\$revision") == 1L && confirmed.getString("\$ownerId") == owner)
                    val id = confirmed.getString("\$id")
                    txMetadataIdBytes(id)
                    onConfirmed(id, range)
                }
                offset = end
            }
        }
    }
}
