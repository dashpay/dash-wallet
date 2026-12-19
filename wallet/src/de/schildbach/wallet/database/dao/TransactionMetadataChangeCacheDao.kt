/*
 * Copyright 2023 Dash Core Group.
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

package de.schildbach.wallet.database.dao

import androidx.room.*
import de.schildbach.wallet.database.entity.TransactionMetadataCacheItem
import de.schildbach.wallet.database.entity.TxMetadataField
import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.TaxCategory

/**
 * @author Eric Britten
 */
@Dao
interface TransactionMetadataChangeCacheDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(transactionMetadata: TransactionMetadataCacheItem)

    @Query("delete from transaction_metadata_cache where id in (:idList)")
    suspend fun removeByIds(idList: List<Long>)

    @Query("DELETE FROM transaction_metadata_cache WHERE id = :id AND cacheTimestamp = :timestamp")
    suspend fun removeIfUnchanged(id: Long, timestamp: Long)

    @Transaction
    suspend fun removeSnapshot(rows: Map<Long, Long>) {
        rows.forEach { (id, timestamp) -> removeIfUnchanged(id, timestamp) }
    }

    @Query("SELECT * FROM transaction_metadata_cache WHERE id = :id AND cacheTimestamp = :timestamp")
    suspend fun snapshotRow(id: Long, timestamp: Long): TransactionMetadataCacheItem?

    /** Confirm only the submitted fields. Reapplying this after a crash is idempotent. */
    @Transaction
    suspend fun acknowledgeSnapshot(rows: Map<Long, Long>, fields: Set<@JvmSuppressWildcards TxMetadataField>) {
        val retained = TxMetadataField.entries.toSet() - fields
        if (retained.isEmpty()) {
            removeSnapshot(rows)
            return
        }
        for ((id, timestamp) in rows) {
            val row = snapshotRow(id, timestamp) ?: continue
            val remaining = row.selectFields(retained)
            if (remaining.hasQueuedFields()) insert(remaining) else removeIfUnchanged(id, timestamp)
        }
    }

    @Query("SELECT * FROM transaction_metadata_cache ORDER BY id")
    suspend fun load(): List<TransactionMetadataCacheItem>

    @Query("SELECT * FROM transaction_metadata_cache WHERE txId = :txId AND cacheTimestamp > :updatedAfter ORDER BY id")
    suspend fun findAfter(txId: TxId, updatedAfter: Long): List<TransactionMetadataCacheItem>

    @Query("SELECT * FROM transaction_metadata_cache WHERE cacheTimestamp <= :updatedBefore ORDER BY id")
    suspend fun findAllBefore(updatedBefore: Long): List<TransactionMetadataCacheItem>

    @Query("SELECT COUNT(1) FROM transaction_metadata_cache WHERE txid = :txId;")
    suspend fun exists(txId: TxId): Boolean

    @Query("SELECT memo FROM transaction_metadata_cache WHERE txId = :txId AND memo IS NOT NULL ORDER BY cacheTimestamp DESC, id DESC LIMIT 1")
    suspend fun latestQueuedMemo(txId: TxId): String?

    @Query("SELECT * FROM transaction_metadata_cache WHERE txid = :txId")
    suspend fun load(txId: TxId): TransactionMetadataCacheItem?

    @Query("SELECT DISTINCT txId FROM transaction_metadata_cache")
    suspend fun getAllTransactionIds(): List<TxId>

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, taxCategory) 
           VALUES (:txId, :cacheTimestamp, :taxCategory)"""
    )
    suspend fun insertTaxCategory(
        txId: TxId,
        taxCategory: TaxCategory,
        cacheTimestamp: Long = System.currentTimeMillis()
    )

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, sentTimestamp) 
           VALUES (:txId, :cacheTimestamp, :sentTimestamp)"""
    )
    suspend fun insertSentTime(txId: TxId, sentTimestamp: Long, cacheTimestamp: Long = System.currentTimeMillis())

    @Query("INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, memo) VALUES(:txId, :cacheTimestamp, :memo)")
    suspend fun insertMemo(txId: TxId, memo: String, cacheTimestamp: Long = System.currentTimeMillis())

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, service) 
           VALUES(:txId, :cacheTimestamp, :service)"""
    )
    suspend fun insertService(txId: TxId, service: String, cacheTimestamp: Long = System.currentTimeMillis())

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, currencyCode, rate) 
           VALUES (:txId, :cacheTimestamp, :currencyCode, :rate)"""
    )
    suspend fun insertExchangeRate(
        txId: TxId,
        currencyCode: String,
        rate: String,
        cacheTimestamp: Long = System.currentTimeMillis()
    )

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, customIconUrl) 
           VALUES (:txId, :cacheTimestamp, :customIconUrl)"""
    )
    suspend fun insertCustomIconUrl(
        txId: TxId,
        customIconUrl: String,
        cacheTimestamp: Long = System.currentTimeMillis()
    )

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, service, taxCategory, customIconUrl, `index`)
           VALUES (:txId, :cacheTimestamp, :service, :taxCategory, :customIconUrl, :index)"""
    )
    suspend fun markGiftCardTx(
        txId: TxId,
        service: String,
        taxCategory: TaxCategory,
        customIconUrl: String?,
        index: Int,
        cacheTimestamp: Long = System.currentTimeMillis()
    )

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, giftCardNumber, giftCardPin, merchantName, originalPrice, merchantUrl, `order`, giftCardChallenge, `index`)
           VALUES (:txId, :cacheTimestamp, :giftCardNumber, :giftCardPin, :merchantName, :originalPrice, :merchantUrl, :order, :giftCardChallenge, :index)"""
    )
    suspend fun insertGiftCardData(
        txId: TxId,
        giftCardNumber: String?,
        giftCardPin: String?,
        merchantName: String?,
        originalPrice: Double?,
        merchantUrl: String?,
        order: String?,
        giftCardChallenge: String?,
        index: Int,
        cacheTimestamp: Long = System.currentTimeMillis()
    )

    @Query(
        """INSERT INTO transaction_metadata_cache (txId, cacheTimestamp, barcodeValue, barcodeFormat, `index`)
           VALUES (:txId, :cacheTimestamp, :barcodeValue, :barcodeFormat, :index)"""
    )
    suspend fun insertBarcode(
        txId: TxId,
        barcodeValue: String?,
        barcodeFormat: String?,
        index: Int,
        cacheTimestamp: Long = System.currentTimeMillis()
    )

    @Query("SELECT COUNT(*) FROM transaction_metadata_cache")
    suspend fun count(): Int

    @Query("SELECT COUNT(DISTINCT txId) FROM transaction_metadata_cache where cacheTimestamp < :beforeTimestamp")
    suspend fun countTransactions(beforeTimestamp: Long): Int

    @Query("DELETE FROM transaction_metadata_cache")
    suspend fun clear()

    @Query("SELECT MAX(cacheTimestamp) FROM transaction_metadata_cache")
    suspend fun lastTransactionTime(): Long

    @Query("""
        SELECT * FROM transaction_metadata_cache
        WHERE cacheTimestamp > :after AND txId IN (
            SELECT txId FROM transaction_metadata
            WHERE timestamp > :after AND timestamp < :maxTimestamp
        )
        ORDER BY cacheTimestamp, id
    """)
    suspend fun getCachedItemsBefore(maxTimestamp: Long, after: Long = Long.MIN_VALUE): List<TransactionMetadataCacheItem>

    @Query("""
        SELECT * FROM transaction_metadata_cache 
        WHERE txId IN (
            SELECT txId FROM transaction_metadata 
            WHERE timestamp < :maxTimestamp
        )
    """)
    fun observeCachedItemsBefore(maxTimestamp: Long): Flow<List<TransactionMetadataCacheItem>>

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM transaction_metadata_cache
            WHERE txId = :txId
              AND sentTimestamp IS :sentTimestamp
              AND taxCategory IS :taxCategory
              AND currencyCode IS :currencyCode
              AND rate IS :rate
              AND memo IS :memo
              AND service IS :service
              AND customIconUrl IS :customIconUrl
              AND giftCardNumber IS :giftCardNumber
              AND giftCardPin IS :giftCardPin
              AND merchantName IS :merchantName
              AND originalPrice IS :originalPrice
              AND barcodeValue IS :barcodeValue
              AND barcodeFormat IS :barcodeFormat
              AND merchantUrl IS :merchantUrl
        )
    """)
    suspend fun has(
        txId: TxId,
        sentTimestamp: Long?,
        taxCategory: TaxCategory?,
        currencyCode: String?,
        rate: String?,
        memo: String?,
        service: String?,
        customIconUrl: String?,
        giftCardNumber: String?,
        giftCardPin: String?,
        merchantName: String?,
        originalPrice: Double?,
        barcodeValue: String?,
        barcodeFormat: String?,
        merchantUrl: String?
    ): Boolean


    suspend fun has(item: TransactionMetadataCacheItem): Boolean {
        return has(
            item.txId,
            item.sentTimestamp,
            item.taxCategory,
            item.currencyCode,
            item.rate,
            item.memo,
            item.service,
            item.customIconUrl,
            item.giftCardNumber,
            item.giftCardPin,
            item.merchantName,
            item.originalPrice,
            item.barcodeValue,
            item.barcodeFormat,
            item.merchantUrl
        )
    }
}
