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

package org.dash.wallet.features.exploredash.data.explore

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.google.zxing.BarcodeFormat
import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.GiftCardRefund

/**
 * txId query parameters are the raw 32 bytes of the transaction id (`Sha256Hash.bytes` /
 * `TxIds.toBytes(hex)`) — the same BLOB the Room type converter stores for [GiftCard.txId].
 */
@Dao
interface GiftCardDao {
    @Insert
    suspend fun insertGiftCard(giftCard: GiftCard)

    @Insert
    suspend fun insertGiftCards(giftCards: List<GiftCard>)

    @Update(entity = GiftCard::class)
    suspend fun updateGiftCard(giftCard: GiftCard): Int

    @Query("SELECT COUNT(*) FROM gift_cards WHERE txId = :txId")
    suspend fun getCardCountForTransaction(txId: ByteArray): Int

    @Query("SELECT * FROM gift_cards WHERE txId = :txId ORDER BY `index` ASC")
    suspend fun getCardForTransaction(txId: ByteArray): List<GiftCard>

    @Query("SELECT * FROM gift_cards WHERE txId = :txId ORDER BY `index` ASC")
    fun observeCardForTransaction(txId: ByteArray): Flow<List<GiftCard>>

    @Query(
        """
        UPDATE gift_cards SET barcodeValue = :value, barcodeFormat = :barcodeFormat
        WHERE txId = :txId AND `index` = :index
    """
    )
    suspend fun updateBarcode(txId: ByteArray, index: Int, value: String, barcodeFormat: BarcodeFormat)

    @Query("SELECT * FROM gift_cards ORDER BY `index` ASC")
    fun observeGiftCards(): Flow<List<GiftCard>>

    // Refunds of gift card orders

    /** Keeps the row already there: it may name the refund. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRefund(refund: GiftCardRefund): Long

    @Query("SELECT * FROM gift_card_refunds WHERE paymentTxId = :paymentTxId")
    suspend fun getRefund(paymentTxId: TxId): GiftCardRefund?

    @Query("SELECT * FROM gift_card_refunds")
    fun observeRefunds(): Flow<List<GiftCardRefund>>

    @Query("SELECT * FROM gift_card_refunds WHERE refundTxId IS NOT NULL OR labeledTxId IS NOT NULL")
    suspend fun getKnownRefunds(): List<GiftCardRefund>

    /** The orders to match a refund to, matched ones included: the provider named none and no card was delivered. */
    @Query(
        """
        SELECT * FROM gift_card_refunds r WHERE r.isNamed = 0 AND NOT EXISTS (
            SELECT 1 FROM gift_cards c WHERE c.txId = r.paymentTxId AND (
                IFNULL(c.number, '') != '' OR IFNULL(c.pin, '') != '' OR
                IFNULL(c.barcodeValue, '') != '' OR IFNULL(c.merchantUrl, '') != ''
            )
        )
    """
    )
    suspend fun getOpenRefunds(): List<GiftCardRefund>

    /** Records a refund found by matching, or withdraws it (null); never replaces one the provider named. */
    @Query("UPDATE gift_card_refunds SET refundTxId = :refundTxId WHERE paymentTxId = :paymentTxId AND isNamed = 0")
    suspend fun setMatchedRefund(paymentTxId: TxId, refundTxId: TxId?): Int

    /** Records the refund the provider named, over one found by matching. */
    @Query("UPDATE gift_card_refunds SET refundTxId = :refundTxId, isNamed = 1 WHERE paymentTxId = :paymentTxId")
    suspend fun setNamedRefund(paymentTxId: TxId, refundTxId: TxId): Int

    @Query("UPDATE gift_card_refunds SET labeledTxId = :labeledTxId WHERE paymentTxId = :paymentTxId")
    suspend fun setRefundLabeled(paymentTxId: TxId, labeledTxId: TxId?)

    @Query("SELECT EXISTS(SELECT 1 FROM gift_card_refunds WHERE refundTxId = :txId)")
    suspend fun isRefund(txId: TxId): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM gift_card_refunds WHERE refundTxId = :txId)")
    fun observeIsRefund(txId: TxId): Flow<Boolean>

    /** The merchant of the order [txId] refunds: empty when its name isn't stored, null when [txId] is no refund. */
    @Query(
        """
        SELECT IFNULL(c.merchantName, '') FROM gift_card_refunds r
        LEFT JOIN gift_cards c ON c.txId = r.paymentTxId
        WHERE r.refundTxId = :txId ORDER BY c.`index` LIMIT 1
    """
    )
    fun observeRefundMerchant(txId: TxId): Flow<String?>

    @Query("DELETE FROM gift_card_refunds")
    suspend fun clearRefunds()
}
