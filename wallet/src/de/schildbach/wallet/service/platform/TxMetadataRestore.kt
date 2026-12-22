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
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.common.base.Stopwatch
import com.google.zxing.BarcodeFormat
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Phase
import de.schildbach.wallet.service.platform.TxMetadataRestoreStatus.Result
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataDocument
import de.schildbach.wallet.service.platform.sdk.TxMetadataReadProgress
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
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
import org.dash.wallet.txmetadata.TxMetadataItem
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
    private val state = MutableStateFlow(TxMetadataRestoreStatus())
    val status = state.asStateFlow()

    fun resetStatus() {
        state.value = TxMetadataRestoreStatus()
    }

    // stopSync can reset the wallet while an SDK call is still unwinding.
    private inline fun report(change: (TxMetadataRestoreStatus) -> TxMetadataRestoreStatus) {
        state.update { if (it.phase == Phase.IDLE) it else change(it) }
    }

    private fun readProgress(retryIds: Set<String>) = object : TxMetadataReadProgress(retryIds) {
        override fun pageFetched(count: Int, unreadable: Int, last: Boolean) = report {
            it.copy(
                phase = if (last) Phase.DECRYPTING else Phase.FETCHING,
                pages = it.pages + 1,
                fetched = it.fetched + count,
                checked = it.checked + unreadable,
                skipped = it.skipped + unreadable
            )
        }

        override fun retryFetched(readable: Boolean) = report {
            if (readable) it.copy(fetched = it.fetched + 1) else it.copy(skipped = it.skipped + 1)
        }

        override fun documentChecked(readable: Boolean) = report {
            it.copy(phase = Phase.DECRYPTING, checked = it.checked + 1,
                skipped = it.skipped + if (readable) 0 else 1)
        }
    }

    /** Serialize periodic and post-publish sweeps, including the completion check. */
    suspend fun restore(
        owner: String,
        config: DashPayConfig,
        fetch: suspend (Long, TxMetadataReadProgress) -> Map<SdkTxMetadataDocument, List<TxMetadataItem>>
    ) = restoreMutex.withLock {
        state.value = TxMetadataRestoreStatus(phase = Phase.PREPARING)
        try {
            runSweep(owner, config, fetch)
            currentCoroutineContext().ensureActive()
            report { it.copy(result = if (it.skipped == 0) Result.COMPLETE else Result.INCOMPLETE) }
        } catch (e: CancellationException) {
            report { it.copy(result = Result.CANCELLED) }
            throw e
        } catch (e: Exception) {
            report { it.copy(result = Result.FAILED) }
            throw e
        }
    }

    private suspend fun runSweep(
        owner: String,
        config: DashPayConfig,
        fetch: suspend (Long, TxMetadataReadProgress) -> Map<SdkTxMetadataDocument, List<TxMetadataItem>>
    ) {
        // The previous boolean marker could not identify documents skipped by older builds.
        // Discover those once. The timestamp also covers histories with no importable rows.
        val checkpoint = longPreferencesKey("tx_metadata_restore_v2_$owner")
        val retryKey = stringSetPreferencesKey("tx_metadata_unreadable_$owner")
        val orderKey = stringSetPreferencesKey("tx_metadata_retry_order_$owner")
        val memoRepair = booleanPreferencesKey("tx_metadata_memo_clears_$owner")
        val repairNeeded = config.getPreservingErrors(memoRepair) != true
        val scannedThrough = config.getPreservingErrors(checkpoint)
        val retryIds = config.getPreservingErrors(retryKey).orEmpty()
        val savedOrder = config.getPreservingErrors(orderKey).orEmpty()
        val progress = readProgress(retryIds)
        val watch = Stopwatch.createStarted()
        val importedThrough = if (documents.countAllRequests() == 0) 0L else documents.getLastTimestamp()
        val latest = maxOf(importedThrough, scannedThrough ?: 0L)
        val overlap = 10 * DateUtils.MINUTE_IN_MILLIS
        val incrementalSince = if (latest < System.currentTimeMillis() - overlap) latest else latest - overlap
        val since = if (scannedThrough == null) 0L else incrementalSince
        report { it.copy(phase = Phase.FETCHING) }
        val items = fetch(since, progress)
        currentCoroutineContext().ensureActive()
        // Room may advance the incremental window on the very first commit. Persist new
        // gaps first, but retain recovered IDs until every document transaction commits.
        val journal = retryIds + progress.unreadableIds
        // A point read outside the inclusive window has no cursor position. Keep just the
        // ordered document IDs for timestamp ties with an outstanding retry, never payloads.
        val ties = retryTies(progress, savedOrder, journal)
        val order = ties.mapTo(mutableSetOf()) { it.joinToString(",") }
        if (order != savedOrder) {
            config.editPreferences { prefs ->
                prefs[retryKey] = journal
                prefs[orderKey] = order
            }
        } else if (journal != retryIds) {
            config.set(retryKey, journal)
        }
        val positions = buildMap {
            // An old journal can lack cursor order. Treat its point-only recovery as
            // earlier than any already imported tie instead of guessing from the ID.
            for (id in retryIds) if (id !in progress.pageTimestamps) put(id, -1)
            for (group in ties) group.forEachIndexed { index, id -> put(id, index) }
        }
        val remaining = journal.toMutableSet()
        if (remaining.isNotEmpty()) items.keys.forEach { remaining.remove(it.id) }
        report { it.copy(phase = Phase.PREPARING, fetched = maxOf(it.fetched, items.size), skipped = remaining.size) }
        if (repairNeeded) documents.repairIgnoredMemoClears()
        val pending = pendingTxMetadata(items) { documents.importedTxIds(it.id).toSet() }
        report { it.copy(phase = Phase.IMPORTING, pending = pending.size) }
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
                            applyItem(doc, txId, item, historical, positions)?.let { icons[txId] = it }
                            changed = true
                        }
                    }
                    if (changed) {
                        applied++
                        report { it.copy(applied = applied) }
                    }
                    // A rolled-back document must never start its asynchronous icon downloads.
                    icons.forEach { (txId, url) -> provider.fetchPlatformIcon(txId, url) }
                }
            }
        }
        report { it.copy(phase = Phase.FINALIZING) }
        currentCoroutineContext().ensureActive()
        val through = maxOf(latest, progress.latestPageTimestamp)
        if (repairNeeded || through != scannedThrough || remaining != journal) {
            config.editPreferences { prefs ->
                prefs[checkpoint] = through
                if (repairNeeded) prefs[memoRepair] = true
                if (remaining.isEmpty()) prefs.remove(retryKey) else prefs[retryKey] = remaining
                val outstanding = ties.filter { group -> group.any { it in remaining } }
                if (outstanding.isEmpty()) prefs.remove(orderKey)
                else prefs[orderKey] = outstanding.mapTo(mutableSetOf()) { it.joinToString(",") }
            }
        }
        log.info(
            "TxMetadata fetch summary: {} document(s) at or after {}, {} applied, {} stored item(s); took {}",
            items.size, since, applied, documents.countAllRequests(), watch
        )
    }

    private fun retryTies(
        progress: TxMetadataReadProgress, saved: Set<String>, journal: Set<String>
    ): List<List<String>> {
        if (journal.isEmpty()) return emptyList()
        // A fresh inclusive search supplies the complete tie, even when it spans pages.
        // Base58 IDs cannot contain the separator. Never infer order from the ID itself.
        val page = progress.pageTimestamps
        val retained = saved.map { it.split(',') }.filter { group -> group.none { it in page } }
        val current = page.keys.groupBy { page.getValue(it) }.values
            .filter { group -> group.size > 1 && group.any { it in journal } }
        return retained + current
    }

    /** Store the original remote fields even when a newer queued edit wins in the visible row. */
    private suspend fun applyItem(
        doc: SdkTxMetadataDocument, txId: TxId, item: TxMetadataItem, historical: Boolean,
        positions: Map<String, Int>
    ): String? {
        // findAfter already restricts both the transaction ID and the timestamp.
        val edits = changes.findAfter(txId, doc.updatedAt)
        // Already imported siblings are absent from pending, but still determine precedence.
        val position = positions[doc.id]
        val tied = if (position == null) emptyList() else documents.tiedDocuments(txId, doc.updatedAt)
            .filter { it.id != doc.id }
            .sortedBy { positions[it.id] ?: Int.MAX_VALUE }
        val later = if (position == null || position < 0) tied else tied.filter {
            (positions[it.id] ?: Int.MAX_VALUE) > position
        }
        // Older point retries and historical gap fills must not undo a later clear (or edit).
        val memo = item.memo?.takeIf {
            later.none { it.memo != null } && edits.none { it.memo != null } &&
                (position == null || changes.latestQueuedMemo(txId) == null) &&
                (documents.lastMemoTimestamp(txId) ?: Long.MIN_VALUE) <= doc.updatedAt
        }
        val category = item.taxCategory?.let { TaxCategory.fromValue(it) }
        val hasRate = item.exchangeRate != null && item.currencyCode != null
        val applyRate = hasRate && edits.none { it.rate != null && it.currencyCode != null }
        val metadata = TransactionMetadata(
            txId, item.timestamp?.takeUnless { edits.any { it.sentTimestamp != null } } ?: 0L,
            Coin.ZERO, TransactionCategory.Invalid,
            taxCategory = category.takeUnless { edits.any { it.taxCategory != null } },
            currencyCode = item.currencyCode.takeIf { applyRate },
            rate = item.exchangeRate?.toString()?.takeIf { applyRate },
            memo = memo.orEmpty(),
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
        val fillOnly = historical || later.isNotEmpty()
        if (fillOnly && memo != null) {
            // A late successor may supersede its own predecessor, never an unrelated local edit.
            tied.lastOrNull { it.memo != null }?.memo?.let { previous ->
                documents.replaceTiedMemo(txId, previous, memo)
            }
        }
        provider.syncPlatformMetadata(txId, metadata, card, fillMissingOnly = fillOnly, memoPresent = memo != null)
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
        // Room breaks timestamp ties by rowid. Restore that order inside the same transaction
        // without replaying the later documents' UI changes, queue writes or icon downloads.
        for (sibling in later) documents.insert(sibling)
        val url = item.customIconUrl?.takeIf { it.isNotEmpty() && edits.none { it.customIconUrl != null } }
        return url?.takeUnless { fillOnly && documents.hasStoredIcon(txId) }
    }
}
