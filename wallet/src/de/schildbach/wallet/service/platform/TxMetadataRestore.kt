/*
 * Copyright 2022 Dash Core Group.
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

package de.schildbach.wallet.service.platform

import android.text.format.DateUtils
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.google.common.base.Stopwatch
import com.google.zxing.BarcodeFormat
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataDocument
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.dash.wallet.common.data.TaxCategory
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.transactions.TransactionCategory
import org.dashj.platform.wallet.TxMetadataItem
import org.slf4j.LoggerFactory

/** Use the same pending items for SDK prefetch and import, including gaps left by older wallets. */
internal suspend fun <D> pendingTxMetadata(
    items: Map<D, List<TxMetadataItem>>,
    imported: suspend (D) -> Set<TxId>
): Map<D, List<Pair<TxId, TxMetadataItem>>> = buildMap {
    for ((doc, list) in items) {
        val held = imported(doc)
        val pending = list.mapNotNull { item ->
            if (!item.isNotEmpty() || item.txId.size != TxId.LENGTH) return@mapNotNull null
            val txId = TxId(item.txId.reversedArray())
            if (txId in held) null else txId to item
        }
        if (pending.isNotEmpty()) put(doc, pending)
    }
}

internal class TxMetadataRestore(
    private val provider: TransactionMetadataProvider,
    private val changes: TransactionMetadataChangeCacheDao,
    private val documents: TransactionMetadataDocumentDao
) {
    private val log = LoggerFactory.getLogger(TxMetadataRestore::class.java)

    private val restoreMutex = Mutex()

    /** Serialize periodic and post-publish sweeps, including the completion check. */
    suspend fun restore(
        owner: String,
        config: DashPayConfig,
        fetch: suspend (Long) -> Map<SdkTxMetadataDocument, List<TxMetadataItem>>
    ) = restoreMutex.withLock {
        val completed = booleanPreferencesKey("tx_metadata_atomic_import_rescan_v1_$owner")
        val rescan = config.getPreservingErrors(completed) != true
        val watch = Stopwatch.createStarted()
        val latest = if (documents.countAllRequests() == 0) 0L else documents.getLastTimestamp()
        val overlap = 10 * DateUtils.MINUTE_IN_MILLIS
        val incrementalSince = if (latest < System.currentTimeMillis() - overlap) latest else latest - overlap
        val since = if (rescan) 0L else incrementalSince
        val items = fetch(since)
        val pending = pendingTxMetadata(items) { documents.importedTxIds(it.id).toSet() }
        var applied = 0
        if (pending.isNotEmpty()) {
            val txIds = pending.values.flatMap { list -> list.map { it.first } }
            provider.withBatchedImport(txIds) {
                // Historical gaps only fill empty fields. Visit the newest gap first so that an
                // older value cannot win when several missing documents describe the same tx.
                val (history, current) = pending.entries.partition { it.key.updatedAt < incrementalSince }
                for ((doc, list) in history.asReversed() + current) {
                    val historical = doc.updatedAt < incrementalSince
                    currentCoroutineContext().ensureActive()
                    val icons = mutableMapOf<TxId, String>()
                    var changed = false
                    documents.importDocument(doc.id) { held ->
                        // Keep the snapshot fixed. A document may contain several edits to one tx.
                        for ((txId, item) in if (historical) list.asReversed() else list) {
                            if (txId in held) continue
                            currentCoroutineContext().ensureActive()
                            applyItem(doc, txId, item, historical)?.let { icons[txId] = it }
                            changed = true
                        }
                    }
                    if (changed) applied++
                    // A rolled-back document must never start its asynchronous icon downloads.
                    icons.forEach { (txId, url) -> provider.fetchPlatformIcon(txId, url) }
                }
            }
        }
        // Never mark a failed or interrupted sweep complete. Retrying from zero is safe because
        // each committed (document, transaction) pair is rechecked in the Room transaction.
        if (rescan) {
            currentCoroutineContext().ensureActive()
            config.set(completed, true)
        }
        log.info(
            "TxMetadata fetch summary: {} document(s) at or after {}, {} applied, {} stored item(s); took {}",
            items.size, since, applied, documents.countAllRequests(), watch
        )
    }

    /** Store the original remote fields even when a newer queued edit wins in the visible row. */
    private suspend fun applyItem(
        doc: SdkTxMetadataDocument, txId: TxId, item: TxMetadataItem, historical: Boolean
    ): String? {
        // findAfter already restricts both the transaction ID and the timestamp.
        val edits = changes.findAfter(txId, doc.updatedAt)
        val category = item.taxCategory?.let { TaxCategory.fromValue(it) }
        val hasRate = item.exchangeRate != null && item.currencyCode != null
        val applyRate = hasRate && edits.none { it.rate != null && it.currencyCode != null }
        val metadata = TransactionMetadata(
            txId, item.timestamp?.takeUnless { edits.any { it.sentTimestamp != null } } ?: 0L,
            Coin.ZERO, TransactionCategory.Invalid,
            taxCategory = category.takeUnless { edits.any { it.taxCategory != null } },
            currencyCode = item.currencyCode.takeIf { applyRate },
            rate = item.exchangeRate?.toString()?.takeIf { applyRate },
            memo = item.memo.takeUnless { edits.any { it.memo != null } }.orEmpty(),
            service = item.service.takeUnless { edits.any { it.service != null } }
        )
        val card = GiftCard(
            txId,
            merchantName = item.merchantName.takeUnless { edits.any { it.merchantName != null } }.orEmpty(),
            price = item.originalPrice.takeUnless { edits.any { it.originalPrice != null } } ?: 0.0,
            number = item.giftCardNumber.takeUnless { edits.any { it.giftCardNumber != null } },
            pin = item.giftCardPin.takeUnless { edits.any { it.giftCardPin != null } },
            barcodeValue = item.barcodeValue.takeUnless { edits.any { it.barcodeValue != null } },
            barcodeFormat = item.barcodeFormat?.takeUnless { edits.any { it.barcodeFormat != null } }?.let { format ->
                BarcodeFormat.values().firstOrNull { it.name == format }
            },
            merchantUrl = item.merchantUrl.takeUnless { edits.any { it.merchantUrl != null } },
            note = item.order.takeUnless { edits.any { it.order != null } },
            index = item.index ?: 0,
            redeemUrlChallenge = item.giftCardChallenge.takeUnless { edits.any { it.giftCardChallenge != null } }
        )
        provider.syncPlatformMetadata(txId, metadata, card, fillMissingOnly = historical)
        documents.insert(
            TransactionMetadataDocument(
                doc.id, doc.updatedAt, txId, sentTimestamp = item.timestamp, taxCategory = category,
                currencyCode = item.currencyCode.takeIf { hasRate }, rate = item.exchangeRate.takeIf { hasRate },
                memo = item.memo, service = item.service, customIconUrl = item.customIconUrl,
                giftCardNumber = item.giftCardNumber, giftCardPin = item.giftCardPin,
                merchantName = item.merchantName, originalPrice = item.originalPrice,
                barcodeValue = item.barcodeValue, barcodeFormat = item.barcodeFormat,
                merchantUrl = item.merchantUrl, order = item.order, giftCardChallenge = item.giftCardChallenge,
                index = item.index
            )
        )
        val url = item.customIconUrl?.takeIf { it.isNotEmpty() && edits.none { it.customIconUrl != null } }
        return url?.takeUnless { historical && documents.hasStoredIcon(txId) }
    }
}
