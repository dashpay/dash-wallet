/*
 * Copyright (c) 2022. Dash Core Group.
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

package de.schildbach.wallet.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.zxing.*
import de.schildbach.wallet.database.dao.AddressMetadataDao
import de.schildbach.wallet.database.dao.IconBitmapDao
import de.schildbach.wallet.database.dao.TransactionMetadataDao
import de.schildbach.wallet.database.dao.TransactionMetadataChangeCacheDao
import de.schildbach.wallet.database.dao.TransactionMetadataDocumentDao
import de.schildbach.wallet.database.dao.TransactionRecordsDao
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.service.platform.sdk.SdkTxMetadataSource
import de.schildbach.wallet.service.platform.sdk.SdkTxPresence
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import org.bitcoinj.coinjoin.utils.CoinJoinTransactionType
import org.bitcoinj.core.*
import org.bitcoinj.core.Address
import org.bitcoinj.script.ScriptPattern
import org.bitcoinj.utils.Fiat
import org.dash.wallet.common.money.MonetaryFormat
import de.schildbach.wallet.util.toSha256Hash
import de.schildbach.wallet.util.toTxId
import org.dash.wallet.common.data.*
import org.dash.wallet.common.data.entity.AddressMetadata
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.IconBitmap
import org.dash.wallet.common.data.entity.TransactionMetadata
import org.dash.wallet.common.services.TransactionMetadataProvider
import org.dash.wallet.common.transactions.TransactionCategory
import de.schildbach.wallet.transactions.TransactionUtils.isEntirelySelf
import org.dash.wallet.common.util.Constants
import org.dash.wallet.features.exploredash.data.explore.GiftCardDao
import org.dash.wallet.integrations.maya.data.SwapOrderDao
import org.slf4j.LoggerFactory
import java.util.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import javax.inject.Inject
import de.schildbach.wallet.transactions.fromTransaction
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat

@OptIn(ExperimentalCoroutinesApi::class)
class WalletTransactionMetadataProvider @Inject constructor(
    private val transactionMetadataDao: TransactionMetadataDao,
    private val addressMetadataDao: AddressMetadataDao,
    private val iconBitmapDao: IconBitmapDao,
    private val walletData: de.schildbach.wallet.data.WalletData,
    private val giftCardDao: GiftCardDao,
    private val transactionRecordsDao: TransactionRecordsDao,
    private val swapOrderDao: SwapOrderDao,
    private val transactionMetadataChangeCacheDao: TransactionMetadataChangeCacheDao,
    private val transactionMetadataDocumentDao: TransactionMetadataDocumentDao,
    private val dashPayConfig: DashPayConfig,
    private val sdkTxMetadataSource: SdkTxMetadataSource
) : TransactionMetadataProvider {
    companion object {
        private val log = LoggerFactory.getLogger(WalletTransactionMetadataProvider::class.java)

        /**
         * Serializes every read-then-write of a `transaction_metadata` row
         * ([updateAndInsertIfNotExist], [syncTransaction], [copyRateIfMissing], the insert in
         * [getTransactionMetadata]) and the icon id write. Several writers read a row, suspend, then write
         * the whole row back ([syncPlatformMetadata], [markGiftCardTransaction]); one
         * interleaved with a targeted write of another column erased that column.
         * One for the process, not per instance: this class is injected unscoped,
         * so Platform sync, the rate copy and the UI each hold their own instance
         * over the same table. Not reentrant: nothing run under it may call back
         * into a locking method.
         */
        private val rowWrites = Mutex()
    }

    /**
     * SDK store rows prefetched by [withBatchedImport] for the txids it was given.
     * Carried in the coroutine context, so it is scoped to that one batch and its
     * caller, never shared with concurrent callers. A txid in [requested] but not
     * in [rows] is known to be absent from the SDK store.
     */
    private class PreparedSdkRows(
        val requested: Set<TxId>,
        val rows: Map<TxId, TransactionMetadata>
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<PreparedSdkRows>
    }

    private val syncScope = CoroutineScope(
        Executors.newFixedThreadPool(5).asCoroutineDispatcher()
    )

    /**
     * Creates the metadata row for [txId] and returns it. The row comes from the
     * dashj wallet's Transaction when it holds the tx, else from the SDK store
     * ([insertSdkTransactionMetadata]); either way the fetched platform metadata
     * documents fill memo, rate, service, tax category and sent time. Null when
     * neither holds the tx. [isSyncingPlatform] keeps a platform sync from
     * queueing values for upload back to platform.
     */
    private suspend fun insertTransactionMetadata(txId: TxId, isSyncingPlatform: Boolean): TransactionMetadata? {
        val walletTx = walletData.wallet!!.getTransaction(txId.toSha256Hash())
        Context.propagate(walletData.wallet!!.context)
        walletTx?.run {
            val txValue = getValue(walletData.wallet!!) ?: Coin.ZERO
            val sentTime = confidence.sentAt?.time
            var updateTime = updateTime.time
            if (sentTime != null && sentTime < updateTime) {
                updateTime = sentTime
            }
            val isInternal = isEntirelySelf(walletData.wallet!!)

            // Search for items from platform
            var hasChanges = false
            val platformSentTimestamp = transactionMetadataDocumentDao.getSentTimestamp(txId)
            val platformMemo = transactionMetadataDocumentDao.getTransactionMemo(txId)
            val platformService = transactionMetadataDocumentDao.getTransactionService(txId)
            val platformTaxCategory = transactionMetadataDocumentDao.getTransactionTaxCategory(txId)
            val platformExchangeRate = transactionMetadataDocumentDao.getTransactionExchangeRate(txId)

            var rate: String? = null
            var code: String? = null

            if (platformSentTimestamp != null) {
                updateTime = platformSentTimestamp;
            } else if (sentTime != null && sentTime < updateTime) {
                updateTime = sentTime
                hasChanges = true
            }

            if (platformExchangeRate != null) {
                rate = platformExchangeRate.rate.toString()
                code = platformExchangeRate.currencyCode
                // if we are pulling from platform, then update the tx object
                exchangeRate = org.bitcoinj.utils.ExchangeRate(Fiat.parseFiat(code, rate))
            } else if (exchangeRate != null) {
                rate = exchangeRate?.fiat?.let { storedRateString(it) }
                code = exchangeRate?.fiat?.currencyCode
                hasChanges = true
            }

            val myMemo = when {
                platformMemo != null -> { memo = platformMemo; platformMemo }
                memo != null -> { hasChanges = true; memo!! }
                else -> ""
            }

            val metadata = TransactionMetadata(
                txId,
                updateTime,
                txValue.toNeutralCoin(),
                TransactionCategory.fromTransaction(type, txValue, isInternal),
                taxCategory = platformTaxCategory?.let { TaxCategory.fromValue(it) },
                currencyCode = code,
                rate = rate,
                memo = myMemo,
                service = platformService
            )
            transactionMetadataDao.insert(metadata)
            // only add to the change cache if some metadata exists and this is not a CoinJoin tx
            val isCoinJoinTx = when (CoinJoinTransactionType.fromTx(this, walletData.wallet!!)) {
                CoinJoinTransactionType.None, CoinJoinTransactionType.Send -> false
                else -> true
            }

            // only save Transaction metadata to
            if (!isCoinJoinTx && metadata.isNotEmpty() && !isSyncingPlatform && hasChanges && shouldSaveToCache()) {
                transactionMetadataChangeCacheDao.insert(TransactionMetadataCacheItem(metadata))
            }
            // Never the row itself: it holds the private memo, and the log is what a
            // user sends to support.
            log.info(
                "txmetadata: inserting row for {} (rate: {}, memo: {} chars, service: {})",
                txId, rate != null, myMemo.length, platformService != null
            )

            importPlatformIconAndGiftCard(txId)

            return metadata
        }

        return insertSdkTransactionMetadata(txId)
    }

    /**
     * Insert path for a transaction the dashj wallet does not hold but the Kotlin
     * SDK's store does: a DashPay one-way-contact receive found by the SDK's contact
     * backfill, or any transaction after the cutover. The row's txid, value, type and
     * time come from the SDK store; memo, exchange rate, service, tax category and
     * sent time come from the fetched platform metadata documents, exactly as for a
     * dashj transaction. Without this the row was never created, and the metadata was
     * DROPPED (2026-10-02, topple testnet, tx e5169bfc).
     *
     * Nothing goes to the change cache: that cache publishes values a local dashj
     * transaction carried and platform lacked, and the SDK store holds no memo or rate.
     */
    private suspend fun insertSdkTransactionMetadata(txId: TxId): TransactionMetadata? {
        val prepared = currentCoroutineContext()[PreparedSdkRows]
        val sdkRow = if (prepared != null && txId in prepared.requested) {
            prepared.rows[txId]
        } else {
            sdkTxMetadataSource.defaultMetadataFor(txId)
        } ?: return null

        val platformSentTimestamp = transactionMetadataDocumentDao.getSentTimestamp(txId)
        val platformMemo = transactionMetadataDocumentDao.getTransactionMemo(txId)
        val platformService = transactionMetadataDocumentDao.getTransactionService(txId)
        val platformTaxCategory = transactionMetadataDocumentDao.getTransactionTaxCategory(txId)
        val platformRate = transactionMetadataDocumentDao.getTransactionExchangeRate(txId)
            ?.takeIf { it.rate != null }

        val metadata = sdkRow.copy(
            timestamp = platformSentTimestamp ?: sdkRow.timestamp,
            taxCategory = platformTaxCategory?.let { TaxCategory.fromValue(it) },
            currencyCode = platformRate?.currencyCode,
            rate = platformRate?.rate,
            memo = platformMemo ?: "",
            service = platformService
        )
        transactionMetadataDao.insert(metadata)
        log.info("txmetadata for {} has no wallet tx, inserted a row from the SDK store", txId)

        importPlatformIconAndGiftCard(txId)
        return metadata
    }

    /** The icon and gift card parts of the platform metadata documents for [txId]. */
    private suspend fun importPlatformIconAndGiftCard(txId: TxId) {
        val platformIconUrl = transactionMetadataDocumentDao.getTransactionIconUrl(txId)

        if (!platformIconUrl.isNullOrEmpty()) {
            try {
                updateIcon(txId, platformIconUrl)
            } catch (ex: Exception) {
                log.error("Failed to make an http call for icon: $platformIconUrl")
            }
        }

        val giftCardNumber = transactionMetadataDocumentDao.getGiftCardNumber(txId)
        val giftCardPin = transactionMetadataDocumentDao.getGiftCardPin(txId)
        val merchantName = transactionMetadataDocumentDao.getMerchantName(txId)
        val giftCardPrice = transactionMetadataDocumentDao.getOriginalPrice(txId)
        val barcodeValue = transactionMetadataDocumentDao.getBarcodeValue(txId)
        val barcodeFormat = transactionMetadataDocumentDao.getBarcodeFormat(txId)
        val merchantUrl = transactionMetadataDocumentDao.getMerchantUrl(txId)

        val giftCard = GiftCard(
            txId,
            merchantName ?: "",
            giftCardPrice ?: 0.0,
            giftCardNumber,
            giftCardPin,
            barcodeValue,
            barcodeFormat?.let { BarcodeFormat.valueOf(it) },
            merchantUrl
        )
        insertOrUpdateGiftCard(giftCard)
    }

    private suspend fun shouldSaveToCache(): Boolean {
        val currentTime = System.currentTimeMillis()
        val shouldSaveToCache = true // for now always save to cache to support past, future saving of metadata
        log.info(
            "saving to cache: {} = saving: {} && current: {} > safe after: {}",
            shouldSaveToCache,
            dashPayConfig.isSavingToNetwork(),
            Date(currentTime),
            Date(dashPayConfig.getSaveAfterTimestamp())
        )
        return shouldSaveToCache
    }

    /**
     * Runs [update] on the metadata row for [txId], creating the row first when
     * there is none: from the dashj wallet or the SDK store, else from
     * [fallbackMetadata]. When none of those yields a row the change is dropped
     * and logged as DROPPED.
     */
    private suspend fun updateAndInsertIfNotExist(
        txId: TxId,
        isSyncingPlatform: Boolean,
        fallbackMetadata: TransactionMetadata? = null,
        update: suspend (TransactionMetadata) -> Unit
    ): Unit = rowWrites.withLock {
        val existing = transactionMetadataDao.load(txId)

        if (existing != null) {
            // Per-transaction: DEBUG. On a 33k-tx wallet this line alone ran
            // to thousands per metadata re-merge (Phase 1a item 5).
            log.debug("txmetadata for {} exists, only do update", txId)
            update(existing)
        } else {
            log.info("txmetadata for $txId does not exist, perform insert, then update")
            // insertTransactionMetadata derives the row from the dashj wallet
            // Transaction, else from the SDK store, and returns null only when
            // neither holds the tx (or the SDK is not running). Fall back to the
            // caller-supplied minimal row so the edit still persists in the same
            // table under the same TxId key.
            val inserted = insertTransactionMetadata(txId, isSyncingPlatform)
                ?: fallbackMetadata?.also {
                    log.info("txmetadata for $txId has no wallet tx, inserting SDK fallback row")
                    transactionMetadataDao.insert(it)
                }
            if (inserted == null) {
                // The metadata is dropped here. Never silent: this is precisely
                // how fetched platform metadata went missing without a trace.
                log.warn(
                    "txmetadata for {} DROPPED — no wallet tx, not in the SDK store, and no fallback row; " +
                        "any platform metadata for this transaction will not be displayed",
                    txId
                )
            }
            inserted?.let { update(it) }
        }
    }

    /**
     * Prefetches, in one SDK batch, the store rows for the txids in [txIds] that
     * have no metadata row and are not in the dashj wallet — the ones whose import
     * would otherwise each run the SDK lookup and its wallet-wide walker work.
     * [block] then reads them from the coroutine context ([PreparedSdkRows]).
     */
    override suspend fun <T> withBatchedImport(txIds: Collection<TxId>, block: suspend () -> T): T {
        val wallet = walletData.wallet
        val needSdk = txIds.toSet().filter { txId ->
            wallet?.getTransaction(txId.toSha256Hash()) == null && !transactionMetadataDao.exists(txId)
        }
        if (needSdk.isEmpty()) return block()
        val rows = sdkTxMetadataSource.defaultMetadataFor(needSdk)
        log.info("txmetadata batch: prefetched {} of {} SDK store row(s)", rows.size, needSdk.size)
        return withContext(PreparedSdkRows(needSdk.toSet(), rows)) { block() }
    }

    override suspend fun importTransactionMetadata(txId: TxId) {
        updateAndInsertIfNotExist(txId, false) { }
    }

    override suspend fun setTransactionMetadata(transactionMetadata: TransactionMetadata) {
        transactionMetadataDao.insert(transactionMetadata)
    }

    override suspend fun setTransactionTaxCategory(
        txId: TxId,
        taxCategory: TaxCategory,
        isSyncingPlatform: Boolean,
        fallbackMetadata: TransactionMetadata?
    ) {
        updateAndInsertIfNotExist(txId, isSyncingPlatform, fallbackMetadata) {
            transactionMetadataDao.updateTaxCategory(txId, taxCategory)
            if (!isSyncingPlatform && shouldSaveToCache()) {
                transactionMetadataChangeCacheDao.insertTaxCategory(txId, taxCategory)
            }
        }
    }

    override suspend fun setTransactionSentTime(
        txId: TxId,
        timestamp: Long,
        isSyncingPlatform: Boolean
    ) {
        updateAndInsertIfNotExist(txId, isSyncingPlatform) {
            transactionMetadataDao.updateSentTime(txId, timestamp)
            if (!isSyncingPlatform && shouldSaveToCache()) {
                transactionMetadataChangeCacheDao.insertSentTime(txId, timestamp)
            }
        }
    }

    override suspend fun syncPlatformMetadata(
        txId: TxId,
        metadata: TransactionMetadata,
        giftCard: GiftCard?,
        iconUrl: String?
    ) {
        // Pass the platform row as the fallback. Without it, a transaction the
        // HELD dashj wallet does not hold — post-cutover that is essentially
        // every transaction on an SDK-owned wallet — took the
        // insertTransactionMetadata() == null branch, found no fallback, and the
        // fetched metadata was DISCARDED before reaching the table the UI reads.
        // The wallet fetched thousands of documents and displayed none of them
        // (field report, 11.10.93). Same defect class as the CSV exporter and the
        // "Past" upload gate: a read that still assumed dashj owns the wallet.
        updateAndInsertIfNotExist(txId, true, fallbackMetadata = metadata) { existing ->
            val updated = existing.copy(
                // txId and value are kept the same
                txId = existing.txId,
                value = existing.value,
                // update the rest from platform if not empty, otherwise keep existing
                type = metadata.type.takeIf { it != TransactionCategory.Invalid } ?: existing.type,
                taxCategory = metadata.taxCategory ?: existing.taxCategory,
                // The pair or nothing: a rate without its currency, or the "null"
                // text an older merge produced, must not replace a stored rate.
                currencyCode = if (hasStoredRate(metadata.currencyCode, metadata.rate)) {
                    metadata.currencyCode
                } else {
                    existing.currencyCode ?: metadata.currencyCode
                },
                rate = if (hasStoredRate(metadata.currencyCode, metadata.rate)) metadata.rate else existing.rate,
                memo = metadata.memo.ifEmpty { existing.memo },
                service = metadata.service ?: existing.service,
                timestamp = metadata.timestamp.takeIf { it != 0L } ?: existing.timestamp
            )

            transactionMetadataDao.update(updated)
            // What actually landed in the UI-visible table, per field. This is
            // the boundary where fetched platform metadata becomes displayable,
            // so a memo that is on the network but absent on screen is either
            // logged here as applied (=> a render problem) or never reaches
            // here (=> a sync problem). Memo length only; never its text.
            // DEBUG since Phase 1a item 5: per-transaction, and a full re-merge
            // on the reference install wrote 12,646 of these in 23 seconds.
            log.debug(
                "platform metadata merged for {}: memo={} rate={} service={} taxCategory={}",
                txId,
                updated.memo.length.takeIf { it > 0 }?.let { "$it chars" } ?: "none",
                updated.rate?.let { "$it ${updated.currencyCode}" } ?: "none",
                updated.service ?: "none",
                updated.taxCategory?.name ?: "none"
            )
        }

        if (giftCard != null) {
            insertOrUpdateGiftCard(giftCard)
        }

        if (!iconUrl.isNullOrEmpty()) {
            try {
                updateIcon(txId, iconUrl)
            } catch (ex: Exception) {
                log.error("Failed to make an http call for icon: $iconUrl")
            }
        }
    }

    override suspend fun setTransactionType(txId: TxId, type: Int, isSyncingPlatform: Boolean) {
        TODO("Not yet implemented")
    }

    override suspend fun setTransactionExchangeRate(txId: TxId, exchangeRate: ExchangeRate, isSyncingPlatform: Boolean) {
        if (exchangeRate.rate != null) {
            updateAndInsertIfNotExist(txId, isSyncingPlatform) {
                transactionMetadataDao.updateExchangeRate(
                    txId,
                    exchangeRate.currencyCode,
                    exchangeRate.rate!!
                )
                if (!isSyncingPlatform && shouldSaveToCache()) {
                    transactionMetadataChangeCacheDao.insertExchangeRate(
                        txId,
                        exchangeRate.currencyCode,
                        exchangeRate.rate!!
                    )
                }
            }
        }
    }

    override suspend fun setTransactionMemo(
        txId: TxId,
        memo: String,
        isSyncingPlatform: Boolean,
        fallbackMetadata: TransactionMetadata?
    ) {
        updateAndInsertIfNotExist(txId, isSyncingPlatform, fallbackMetadata) {
            writeMemo(txId, memo, isSyncingPlatform)
        }
    }

    /** The memo write of an existing row. Caller holds [rowWrites]. */
    private suspend fun writeMemo(txId: TxId, memo: String, isSyncingPlatform: Boolean) {
        transactionMetadataDao.updateMemo(txId, memo)
        if (!isSyncingPlatform && shouldSaveToCache()) {
            transactionMetadataChangeCacheDao.insertMemo(txId, memo)
        }
    }

    /** The service write of an existing row. Caller holds [rowWrites]. */
    private suspend fun writeService(txId: TxId, service: String, isSyncingPlatform: Boolean) {
        transactionMetadataDao.updateService(txId, service)
        if (!isSyncingPlatform && shouldSaveToCache()) {
            transactionMetadataChangeCacheDao.insertService(txId, service)
        }
    }

    override suspend fun setTransactionService(txId: TxId, service: String, isSyncingPlatform: Boolean) {
        updateAndInsertIfNotExist(txId, isSyncingPlatform) {
            writeService(txId, service, isSyncingPlatform)
        }
    }

    override suspend fun markGiftCardTransaction(txId: TxId, service: String, iconUrl: String?) {
        var transactionMetadata: TransactionMetadata
        updateAndInsertIfNotExist(txId, false) {
            transactionMetadata = it.copy(
                service = service,
                taxCategory = TaxCategory.Expense
            )
            transactionMetadataDao.update(transactionMetadata)
            transactionMetadataChangeCacheDao.markGiftCardTx(
                txId,
                service,
                TaxCategory.Expense,
                iconUrl,
                0
            )
        }

        if (!iconUrl.isNullOrEmpty()) {
            try {
                updateIcon(txId, iconUrl)
            } catch (ex: Exception) {
                log.error("Failed to make an http call for icon: $iconUrl")
            }
        }
    }

    override suspend fun forgetTransaction(txId: TxId): Boolean {
        // Fail closed: only proceed when a wallet is available AND says it does not hold the
        // transaction. Without a wallet we cannot tell "never broadcast" from "cannot check
        // right now", and deleting on a guess would discard the memo, tax category and cards of
        // a real payment.
        val wallet = walletData.wallet
        if (wallet == null) {
            // Deferred, not settled: the caller must keep the payment and try again later.
            log.warn("not forgetting {}: no wallet available to confirm the transaction is absent", txId)
            return false
        }
        if (wallet.getTransaction(txId.toSha256Hash()) != null) {
            // Settled: the records describe a real transaction, so there is nothing to discard
            // now or later.
            log.warn("refusing to forget {}: the wallet holds this transaction", txId)
            return true
        }
        // The dashj wallet is not the only record: a transaction the SDK found on its own has
        // real metadata too (see importTransactionMetadata), so the SDK store holding it is the
        // same proof. Only a positive "absent" lets the cleanup go ahead: a store that is not
        // open, or a lookup that failed, says nothing about the transaction.
        val sdkPresence = try {
            sdkTxMetadataSource.presenceOf(txId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("not forgetting {}: the SDK store could not be checked", txId, e)
            return false
        }
        when (sdkPresence) {
            SdkTxPresence.HELD -> {
                log.warn("refusing to forget {}: the SDK store holds this transaction", txId)
                return true
            }
            SdkTxPresence.UNAVAILABLE -> {
                // Deferred, not settled, as with no wallet above.
                log.warn("not forgetting {}: the SDK store is not available to confirm absence", txId)
                return false
            }
            SdkTxPresence.ABSENT -> Unit
        }

        // one Room transaction: a partial cleanup would strand rows with nothing left to retry it
        val cards = transactionRecordsDao.forgetTransaction(txId)
        log.info("forgot transaction {} that was never broadcast ({} gift card(s) removed)", txId, cards)
        return true
    }

    override suspend fun updateGiftCardMetadata(giftCard: GiftCard) {
        // Room's @Update rewrites every column, so a caller passing a partially-populated
        // GiftCard would otherwise null out fields it didn't set (number/pin/note/...).
        // Merge against the stored row so we only ever fill in values, never erase them.
        val existing = giftCardDao.getCardForTransaction(giftCard.txId.bytes).find { it.index == giftCard.index }
        val merged = if (existing == null) {
            giftCard
        } else {
            existing.copy(
                merchantName = giftCard.merchantName.ifEmpty { existing.merchantName },
                price = giftCard.price.takeIf { it != 0.0 } ?: existing.price,
                number = giftCard.number ?: existing.number,
                pin = giftCard.pin ?: existing.pin,
                barcodeValue = giftCard.barcodeValue ?: existing.barcodeValue,
                barcodeFormat = giftCard.barcodeFormat ?: existing.barcodeFormat,
                merchantUrl = giftCard.merchantUrl ?: existing.merchantUrl,
                note = giftCard.note ?: existing.note,
                redeemUrlChallenge = giftCard.redeemUrlChallenge ?: existing.redeemUrlChallenge
            )
        }

        if (existing == null) {
            giftCardDao.insertGiftCard(merged)
        } else {
            giftCardDao.updateGiftCard(merged)
        }

        // for now, only save the first card
        if (merged.index == 0) {
            // use the merged values: the incoming card may be partially populated and
            // must not overwrite fields the stored row already has with nulls
            transactionMetadataChangeCacheDao.insertGiftCardData(
                merged.txId,
                merged.number,
                merged.pin,
                merged.merchantName,
                merged.price,
                merged.merchantUrl,
                merged.note,
                merged.redeemUrlChallenge,
                merged.index
            )
        }
    }

    override suspend fun updateGiftCardBarcode(txId: TxId, index: Int, barcodeValue: String, barcodeFormat: BarcodeFormat) {
        giftCardDao.updateBarcode(txId.bytes, index, barcodeValue, barcodeFormat)
        if (index == 0) {
            transactionMetadataChangeCacheDao.insertBarcode(txId, barcodeValue, barcodeFormat.toString(), index)
        }
    }

    fun syncTransactionBlocking(tx: Transaction) {
        runBlocking {
            syncTransaction(tx)
        }
    }

    suspend fun syncTransaction(tx: Transaction) {
        log.info("sync transaction metadata: ${tx.txId}")
        // One hold of the row lock for the whole sync: the memo and service
        // decisions below are made on the row as it is read here, so a memo the
        // user saves meanwhile waits and is not overwritten by an older one.
        rowWrites.withLock { syncExistingOrInsert(tx) }
    }

    /** [syncTransaction] under the row lock. Caller holds [rowWrites]. */
    private suspend fun syncExistingOrInsert(tx: Transaction) {
        val metadata = syncRateOrInsert(tx) ?: return

        // sync transaction memo
        if (metadata.memo.isNotBlank() && tx.memo == null) {
            tx.memo = metadata.memo
            // Same reasoning as the rate: a memo that was published
            // but never reaches the transaction is invisible in a support
            // log unless the apply itself is recorded. Length only — the
            // memo is private user text and never goes in the log.
            log.info(
                "metadata APPLIED memo ({} chars) to tx {}",
                metadata.memo.length, tx.txId
            )
        } else if (metadata.memo.isNotBlank() && tx.memo != null) {
            log.info("metadata memo SKIPPED for tx {} — transaction already has one", tx.txId)
        } else if (metadata.memo.isBlank() && tx.memo != null) {
            writeMemo(tx.txId.toTxId(), tx.memo!!, isSyncingPlatform = false)
        }

        // sync service name
        if (metadata.service == null) {
            val addressMetadata = getAddressMetadata(tx.txId.toTxId())
            if (addressMetadata?.service != null) {
                writeService(tx.txId.toTxId(), addressMetadata.service, isSyncingPlatform = false)
            }
        }
    }

    /**
     * The rate half of [syncTransaction], or the insert of a missing row. Returns
     * the row as it was read when there was one, null after inserting it. Caller
     * holds [rowWrites].
     */
    private suspend fun syncRateOrInsert(tx: Transaction): TransactionMetadata? {
        val metadata = transactionMetadataDao.load(tx.txId.toTxId())
        if (metadata != null) {
            // it does exist.  Check what is missing in the table vs the transaction
            log.info("sync transaction metadata exists: ${tx.txId}")
            val exchangeRate = tx.exchangeRate
            // A stored rate counts only as a usable pair (hasStoredRate): a row
            // holding the "null" text or no currency has no rate to apply and
            // takes the transaction's.
            val stored = hasStoredRate(metadata.currencyCode, metadata.rate)
            // sync exchange rates
            val storedRate = metadata.rate
            if (stored && storedRate != null && tx.exchangeRate == null) {
                try {
                    tx.exchangeRate = org.bitcoinj.utils.ExchangeRate(
                        Fiat.parseFiat(
                            metadata.currencyCode,
                            // An older writer stored the smallest-unit digits.
                            decimalRateString(storedRate)
                        )
                    )
                    // The whole point of publishing a rate is that it survives a
                    // restore onto another device. Log the APPLY, not just that
                    // metadata existed: a row showing a live rate instead of the
                    // historical one is indistinguishable in a support log from
                    // one that never had metadata at all.
                    log.info(
                        "metadata APPLIED rate {} {} to tx {}",
                        metadata.rate, metadata.currencyCode, tx.txId
                    )
                } catch (e: Exception) {
                    // The transaction id, not the row: the row holds the private memo.
                    log.error("Failed to parse the stored exchange rate of tx {}: {}", tx.txId, e.message, e)
                }
            } else if (stored && tx.exchangeRate != null) {
                // Not a defect — the transaction already carried a local rate
                // (this device sent it). Logged so "no apply" is never
                // ambiguous between "already had one" and "nothing stored".
                log.info("metadata rate SKIPPED for tx {} — transaction already has one", tx.txId)
            } else if (!stored && exchangeRate != null) {
                // The decimal form, like every other writer of this column. This path
                // used to store the fiat value in its smallest unit ("2815000000" for
                // 28.15), which reads back as a rate of billions, and published it.
                val rate = storedRateString(exchangeRate.fiat)
                transactionMetadataDao.updateExchangeRate(
                    tx.txId.toTxId(),
                    exchangeRate.fiat.currencyCode,
                    rate
                )
                transactionMetadataChangeCacheDao.insertExchangeRate(
                    tx.txId.toTxId(),
                    exchangeRate.fiat.currencyCode,
                    rate
                )
            }
            return metadata
        }
        // it does not exist, so import everything from the transaction
        log.info("sync transaction metadata not exists: ${tx.txId}")
        insertTransactionMetadata(tx.txId.toTxId(), false)
        return null
    }

    /**
     * Give the row of [tx] the transaction's exchange rate when the table holds
     * none for it; true when a rate was written. The one-time copy of the dashj
     * wallet's rates ([DashjRateMigration]) uses it, and it does only that:
     *
     * - A row that exists gets its two rate columns set. Its memo, service and
     *   other columns are not read from the transaction, so a memo the user
     *   cleared stays cleared.
     * - A missing row is created as a Platform import creates one, and then given
     *   the rate of [tx] if it has none: the insert reads the transaction from
     *   the wallet loaded NOW, which after a wallet replacement is not the one
     *   [tx] came from. Throws when no row could be created, so the caller does
     *   not count the rate as copied.
     * - Nothing is queued for Platform. These are past transactions: the "Past"
     *   save compares every stored row with what Platform holds and uploads the
     *   difference, under the user's own settings.
     */
    suspend fun copyRateIfMissing(tx: Transaction): Boolean = rowWrites.withLock {
        val fiat = tx.exchangeRate?.fiat ?: return@withLock false
        val txId = tx.txId.toTxId()
        val row = transactionMetadataDao.load(txId)
        when {
            row == null -> {
                // isSyncingPlatform = true is what keeps the new row out of the upload queue.
                insertTransactionMetadata(txId, isSyncingPlatform = true)
                val created = checkNotNull(transactionMetadataDao.load(txId)) {
                    "no metadata row could be created for $txId"
                }
                if (!hasStoredRate(created.currencyCode, created.rate)) {
                    transactionMetadataDao.updateExchangeRate(txId, fiat.currencyCode, storedRateString(fiat))
                }
                true
            }
            hasStoredRate(row.currencyCode, row.rate) -> false
            else -> {
                transactionMetadataDao.updateExchangeRate(txId, fiat.currencyCode, storedRateString(fiat))
                true
            }
        }
    }

    override suspend fun getTransactionMetadata(txId: TxId): TransactionMetadata? {
        var transactionMetadata = transactionMetadataDao.load(txId)
        if (transactionMetadata == null) {
            // Re-read under the row lock: an insert here replaces the row, so it
            // must not land on one another writer created in between.
            rowWrites.withLock {
                if (transactionMetadataDao.load(txId) == null) insertTransactionMetadata(txId, false)
            }
        }

        transactionMetadata = transactionMetadataDao.load(txId)
        if (transactionMetadata != null && transactionMetadata.taxCategory == null) {
            transactionMetadata.taxCategory = getDefaultTaxCategory(txId)
        }
        return transactionMetadata
    }

    /**
     * obtains the default tax category for transfers
     */
    private suspend fun getDefaultTaxCategory(txId: TxId): TaxCategory? {
        val addressMetadata = getAddressMetadata(txId)
        return addressMetadata?.taxCategory
    }

    private suspend fun getAddressMetadata(txId: TxId): AddressMetadata? {
        val tx = walletData.wallet!!.getTransaction(txId.toSha256Hash())
        tx?.run {
            // outgoing transaction, check inputs
            for (input in inputs) {
                if (input.connectedOutput != null) {
                    val output = input.connectedOutput!!
                    val address = when {
                        ScriptPattern.isP2PKH(output.scriptPubKey) ->
                            Address.fromPubKeyHash(
                                walletData.networkParameters,
                                ScriptPattern.extractHashFromP2PKH(output.scriptPubKey)
                            )
                        else -> null // there shouldn't be other output types on our tx's
                    }
                    if (address != null) {
                        val metadata =
                            addressMetadataDao.loadSender(address.toBase58())
                        if (metadata != null) {
                            return metadata
                        }
                    }
                }
            }
            // incoming transaction, checkout outputs
            for (output in outputs) {
                log.info("metadata: $output")
                val address = when {
                    ScriptPattern.isP2PKH(output.scriptPubKey) ->
                        Address.fromPubKeyHash(
                            walletData.networkParameters,
                            ScriptPattern.extractHashFromP2PKH(output.scriptPubKey)
                        )
                    ScriptPattern.isP2SH(output.scriptPubKey) ->
                        Address.fromScriptHash(
                            walletData.networkParameters,
                            ScriptPattern.extractHashFromP2SH(output.scriptPubKey)
                        )
                    else -> null // for now ignore OP_RETURN (DashPay Expense?)
                }
                if (address != null) {
                    val metadata =
                        addressMetadataDao.loadRecipient(address.toBase58())
                    if (metadata != null) {
                        return metadata
                    }
                }
            }
        }
        return null
    }

    override suspend fun getAllTransactionMetadata(): List<TransactionMetadata> {
        val metadataList = transactionMetadataDao.load()
        val hasAddressMetadata = addressMetadataDao.count() != 0
        // look up the transaction metadata and merge with address metadata
        for (metadata in metadataList) {
            if (metadata.taxCategory == null && hasAddressMetadata) {
                // if there is no user specified tax category, then look at address_metadata
                val taxCategory = getDefaultTaxCategory(metadata.txId)

                if (taxCategory != null) {
                    metadata.taxCategory = taxCategory
                }
            }
        }
        return metadataList
    }
    
    override fun observePresentableMetadata(): Flow<Map<TxId, PresentableTxMetadata>> {
        return iconBitmapDao.observeBitmaps()
            .distinctUntilChanged()
            .map { rows ->
                rows.mapValues {
                    // Only keep a single bitmap instance per unique data row
                    BitmapFactory.decodeByteArray(it.value.imageData, 0, it.value.imageData.size)
                }
            }
            .flatMapLatest { bitmaps ->
                combine(
                    giftCardDao.observeGiftCards().distinctUntilChanged(),
                    swapOrderDao.observeOrders().distinctUntilChanged(),
                    transactionMetadataDao.observePresentableMetadata().distinctUntilChanged()
                ) { giftCardList, swapOrders, metadataList ->
                    // combine() re-runs with the same cached metadata instances when only
                    // gift cards or swap orders emit, so decorate copies — mutating in place
                    // would also mutate previously emitted maps and hide the change from
                    // downstream diffing (TxDisplayCacheService).
                    val giftCards = giftCardList.groupBy { it.txId }
                    metadataList.mapValues { (txId, metadata) ->
                        metadata.copy().also { presentable ->
                            presentable.customIconId?.let { iconId ->
                                presentable.icon = bitmaps[iconId]
                            }

                            if (ServiceName.isDashSpend(presentable.service)) {
                                presentable.title = giftCards[txId]?.firstOrNull()?.merchantName
                            }

                            presentable.swapOrder = swapOrders[txId]
                        }
                    }
                }
            }
    }

    override suspend fun getIcon(iconId: TxId): Bitmap? {
        iconBitmapDao.getBitmap(iconId)?.let {
            return BitmapFactory.decodeByteArray(it.imageData, 0, it.imageData.size)
        }

        return null
    }

    override suspend fun markAddressWithTaxCategory(
        address: String,
        isInput: Boolean,
        taxCategory: TaxCategory,
        service: String
    ) {
        // The same address may be used more than once (possibly for two different services or
        // actions); this may not matter as the default tax category is probably the same for each.
        // markAddress uses INSERT OR IGNORE, so a duplicate (address, isInput) is dropped atomically
        // rather than crashing on a UNIQUE constraint failure when callers race on the same key.
        if (addressMetadataDao.markAddress(address, isInput, taxCategory, service) == -1L) {
            log.info("address $address/$isInput was already added")
        }
    }

    override suspend fun maybeMarkAddressWithTaxCategory(
        address: String,
        isInput: Boolean,
        taxCategory: TaxCategory,
        service: String
    ): Boolean {
        // -1L means the row already existed and the insert was ignored (see markAddress).
        return addressMetadataDao.markAddress(address, isInput, taxCategory, service) != -1L
    }

    override fun markAddressAsync(
        address: String,
        isInput: Boolean,
        taxCategory: TaxCategory,
        service: String
    ) {
        syncScope.launch(Dispatchers.IO) {
            markAddressWithTaxCategory(address, isInput, taxCategory, service)
        }
    }

    override suspend fun exists(txId: TxId): Boolean {
        return transactionMetadataDao.exists(txId)
    }

    override fun observeTransactionMetadata(txId: TxId): Flow<TransactionMetadata?> {
        return transactionMetadataDao.observe(txId)
            .distinctUntilChanged()
            .map { transactionMetadata ->
                // if there is no user specified tax category, then look at address_metadata
                if (transactionMetadata != null && transactionMetadata.taxCategory == null) {
                    transactionMetadata.taxCategory = getDefaultTaxCategory(txId)
                }
                transactionMetadata
            }
    }

    private fun updateIcon(txId: TxId, iconUrl: String) {
        val request = Request.Builder().url(iconUrl).get().build()
        Constants.HTTP_CLIENT.newCall(request).enqueue(object: Callback {
            override fun onFailure(call: Call, e: IOException) {
                log.error("Failed to fetch the icon for url: $iconUrl", e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.body?.let {
                    syncScope.launch {
                        try {
                            val originalImageData = it.bytes()
                            // Calculate hash from original image data to have it unified across platforms
                            val imageHash = TxId.of(originalImageData)

                            val bitmap = BitmapFactory.decodeByteArray(originalImageData, 0, originalImageData.size)
                            val icon = resizeIcon(bitmap)
                            val resizedImageData = getBitmapData(icon)

                            iconBitmapDao.addBitmap(IconBitmap(imageHash, resizedImageData, iconUrl, icon.height, icon.width))
                            // Under the row lock: a whole-row writer that read the row
                            // before this would write the old icon id back.
                            rowWrites.withLock { transactionMetadataDao.updateIconId(txId, imageHash) }
                        } catch (ex: Exception) {
                            log.error("Failed to resize and save the icon for url: $iconUrl", ex)
                        }
                    }
                }
            }
        })
    }

    private fun resizeIcon(bitmap: Bitmap): Bitmap {
        var width = bitmap.width
        var height = bitmap.height
        val destSize = 150.0

        if (width > destSize || height > destSize) {
            if (width < height) {
                val scale = destSize / height
                height = destSize.toInt()
                width = (width * scale).toInt()
            } else if (width > height) {
                val scale = destSize / width
                width = destSize.toInt()
                height = (height * scale).toInt()
            }
        }

        return Bitmap.createScaledBitmap(bitmap, width, height, false)
    }

    private fun getBitmapData(bitmap: Bitmap): ByteArray {
        val outputStream = ByteArrayOutputStream()
        outputStream.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }

        return outputStream.toByteArray()
    }

    private suspend fun insertOrUpdateGiftCard(giftCard: GiftCard) {
        if (giftCard.merchantName.isEmpty() && giftCard.number == null && giftCard.pin == null &&
            (giftCard.barcodeValue == null || giftCard.barcodeFormat == null)
        ) {
            // Empty gift card. Nothing to insert/update
            return
        }

        val existingGiftCard = giftCardDao.getCardForTransaction(giftCard.txId.bytes).find { it.index == giftCard.index}

        if (existingGiftCard == null) {
            giftCardDao.insertGiftCard(giftCard)
        } else {
            val updatedGiftCard = existingGiftCard.copy(
                merchantName = giftCard.merchantName.ifEmpty { existingGiftCard.merchantName },
                price = giftCard.price.takeIf { it != 0.0 } ?: existingGiftCard.price,
                number = giftCard.number ?: existingGiftCard.number,
                pin = giftCard.pin ?: existingGiftCard.pin,
                barcodeValue = giftCard.barcodeValue ?: existingGiftCard.barcodeValue,
                barcodeFormat = giftCard.barcodeFormat ?: existingGiftCard.barcodeFormat,
                merchantUrl = giftCard.merchantUrl ?: existingGiftCard.merchantUrl,
                note = giftCard.note ?: existingGiftCard.note,
                redeemUrlChallenge = giftCard.redeemUrlChallenge ?: existingGiftCard.redeemUrlChallenge
            )
            giftCardDao.updateGiftCard(updatedGiftCard)
        }
    }

    override suspend fun clear() {
        transactionMetadataDao.clear()
        addressMetadataDao.clear()
        iconBitmapDao.clear()
    }
}

/**
 * Whether a metadata row's [currencyCode] and [rate] are a rate at all: both
 * present, and the rate not the "null" text an older Platform merge stored when
 * the documents carried none. Mirrors [TransactionMetadataDao.loadHistoricalRates].
 * Pure.
 */
internal fun hasStoredRate(currencyCode: String?, rate: String?): Boolean =
    currencyCode != null && rate != null && rate != "null"

/**
 * The text a transaction's exchange rate is stored as in `transaction_metadata`:
 * the fiat amount per DASH as a decimal ("28.15"), always with a decimal point,
 * never the smallest-unit integer. Single-sourced so the writers of that column
 * cannot disagree on its unit. All eight decimals a fiat amount holds are kept
 * (the display format rounds to four), trimmed to at least two: "28.00",
 * "0.00031245". Pure.
 */
internal fun storedRateString(fiat: Fiat): String =
    java.math.BigDecimal.valueOf(fiat.value, Fiat.SMALLEST_UNIT_EXPONENT).stripTrailingZeros().let {
        if (it.scale() < 2) it.setScale(2) else it
    }.toPlainString()

/**
 * A stored rate string as the decimal it means. An older writer stored the fiat
 * value in its smallest unit, digits only ("2815000000" for 28.15, eight
 * decimals); every other writer stores a decimal with a point. Publishing the
 * digits-only form as a number would publish a rate of billions per DASH, so it
 * is converted here; any other string is returned as it is. Pure.
 */
internal fun decimalRateString(rate: String): String =
    if (rate.isNotEmpty() && rate.all { it in '0'..'9' }) {
        java.math.BigDecimal(rate).movePointLeft(8).stripTrailingZeros().let {
            if (it.scale() < 1) it.setScale(1) else it
        }.toPlainString()
    } else {
        rate
    }
