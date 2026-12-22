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
import de.schildbach.wallet.database.entity.TransactionMetadataDocument
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.ExchangeRate
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.TransactionMetadata

/**
 * @author Eric Britten
 */
@Dao
interface TransactionMetadataDocumentDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(transactionMetadata: TransactionMetadataDocument)

    @Query("SELECT EXISTS(SELECT 1 FROM transaction_metadata WHERE txId = :txId AND customIconId IS NOT NULL)")
    suspend fun hasStoredIcon(txId: TxId): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM transaction_metadata t
            JOIN icon_bitmaps b ON b.id = t.customIconId
            WHERE t.txId = :txId AND b.originalUrl = :url)
    """)
    suspend fun hasIconFrom(txId: TxId, url: String): Boolean

    // Downloads finish out of order. Check the current winner and the local queue
    // in the same statement that attaches the image to the visible transaction.
    @Query("""
        UPDATE transaction_metadata SET customIconId = :iconId
        WHERE txId = :txId AND :url = (
            SELECT customIconUrl FROM transaction_metadata_platform
            WHERE txId = :txId AND customIconUrl IS NOT NULL
            ORDER BY timestamp DESC, rowid DESC LIMIT 1
        ) AND NOT EXISTS (
            SELECT 1 FROM transaction_metadata_cache WHERE txId = :txId AND customIconUrl IS NOT NULL
        )
    """)
    suspend fun attachPlatformIconIfCurrent(txId: TxId, url: String, iconId: TxId): Int

    @Query("SELECT txId FROM transaction_metadata_platform WHERE id = :id")
    suspend fun importedTxIds(id: String): List<TxId>

    /**
     * Recheck the committed keys under the writer lock. The provider's metadata and gift-card
     * writes and every document row in [apply] share this Room transaction and its rollback.
     */
    @Transaction
    suspend fun importDocument(id: String, apply: suspend (Set<TxId>) -> Unit) {
        apply(importedTxIds(id).toSet())
    }

    @Query("SELECT * FROM transaction_metadata_platform ORDER BY timestamp, rowid")
    suspend fun load(): List<TransactionMetadataDocument>

    @Query("SELECT COUNT(*) FROM transaction_metadata_platform WHERE id = :id")
    suspend fun count(id: String): Int

    @Query("""
        SELECT sentTimestamp 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND sentTimestamp is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getSentTimestamp(txId: TxId): Long?

    @Query("""
        SELECT memo 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND memo is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getTransactionMemo(txId: TxId): String?

    @Query("SELECT MAX(timestamp) FROM transaction_metadata_platform WHERE txId = :txId AND memo IS NOT NULL")
    suspend fun lastMemoTimestamp(txId: TxId): Long?

    @Query("SELECT * FROM transaction_metadata_platform WHERE txId = :txId AND timestamp >= :timestamp ORDER BY timestamp, rowid")
    suspend fun storedFrom(txId: TxId, timestamp: Long): List<TransactionMetadataDocument>

    // Read the actual visible fields inside importDocument, without creating or decorating a row.
    @Query("SELECT * FROM transaction_metadata WHERE txId = :txId")
    suspend fun visibleMetadata(txId: TxId): TransactionMetadata?

    @Query("SELECT * FROM gift_cards WHERE txId = :txId AND `index` = :cardIndex")
    suspend fun visibleCard(txId: TxId, cardIndex: Int): GiftCard?

    // Older builds recorded the clear but kept displaying the previous Platform memo.
    // Repair only a known stale value, never an unrelated local note or a queued edit.
    @Query("""
        UPDATE transaction_metadata SET memo = ''
        WHERE memo != ''
          AND txId IN (SELECT txId FROM transaction_metadata_platform WHERE memo = '')
          AND NOT EXISTS (
              SELECT 1 FROM transaction_metadata_cache c
              WHERE c.txId = transaction_metadata.txId AND c.memo IS NOT NULL
          )
          AND (SELECT p.memo FROM transaction_metadata_platform p
               WHERE p.txId = transaction_metadata.txId AND p.memo IS NOT NULL
               ORDER BY p.timestamp DESC, p.rowid DESC LIMIT 1) = ''
          AND EXISTS (
              SELECT 1 FROM transaction_metadata_platform old
              WHERE old.txId = transaction_metadata.txId AND old.memo = transaction_metadata.memo
          )
    """)
    suspend fun repairIgnoredMemoClears(): Int

    @Query("UPDATE transaction_metadata SET rate = NULL WHERE rate = 'null'")
    suspend fun repairMissingRates(): Int

    @Query("""
        SELECT service 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND service is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getTransactionService(txId: TxId): String?

    @Query("""
        SELECT taxCategory 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND taxCategory is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getTransactionTaxCategory(txId: TxId): String?

    @Query("""
        SELECT rate, currencyCode
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND rate IS NOT NULL AND currencyCode IS NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getTransactionExchangeRate(txId: TxId): ExchangeRate?

    @Query("""
        SELECT customIconUrl 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND customIconUrl is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getTransactionIconUrl(txId: TxId): String?

    @Query("""
        SELECT giftCardNumber 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND giftCardNumber is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getGiftCardNumber(txId: TxId): String?

    @Query("""
        SELECT giftCardPin 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND giftCardPin is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getGiftCardPin(txId: TxId): String?

    @Query("""
        SELECT merchantName 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND merchantName is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getMerchantName(txId: TxId): String?

    @Query("""
        SELECT originalPrice 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND originalPrice is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getOriginalPrice(txId: TxId): Double?

    @Query("""
        SELECT barcodeValue 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND barcodeValue is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getBarcodeValue(txId: TxId): String?

    @Query("""
        SELECT barcodeFormat 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND barcodeFormat is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getBarcodeFormat(txId: TxId): String?

    @Query("""
        SELECT merchantUrl 
        FROM transaction_metadata_platform 
        WHERE txId = :txId 
            AND merchantUrl is NOT NULL
        ORDER BY timestamp DESC, rowid DESC
        LIMIT 1
    """)
    suspend fun getMerchantUrl(txId: TxId): String?

    @Query("SELECT MAX(timestamp) FROM transaction_metadata_platform")
    suspend fun getLastTimestamp() : Long

    @Query("SELECT COUNT(*) FROM transaction_metadata_platform")
    suspend fun countAllRequests(): Int

    @Query("DELETE FROM transaction_metadata_platform")
    suspend fun clear()

    @Query("SELECT * FROM transaction_metadata_platform WHERE txId = :txId ORDER BY timestamp, rowid")
    suspend fun getTransactionMetadata(txId: TxId): List<TransactionMetadataDocument>
}
