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
import androidx.room.Transaction
import androidx.room.Update
import com.google.zxing.BarcodeFormat
import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.data.TxId
import org.dash.wallet.common.data.entity.GiftCard
import org.dash.wallet.common.data.entity.GiftCardRefund

/** An order whose payment is in the wallet; [orderId] is null for one restored without it. */
data class PaidGiftCardOrder(val txId: TxId, val orderId: String?)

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

    /**
     * Fills in the stored card with what [giftCard] knows, or saves it when there is none. The row is read and
     * written in one transaction: a delivery and a restore of the same card can come at the same moment, and
     * neither may write back a row read before the other's change.
     *
     * @param keepMerchantName whether a stored merchant name stays, so that [giftCard]'s only fills in a missing one
     * @return the card as stored
     */
    @Transaction
    suspend fun mergeGiftCard(giftCard: GiftCard, keepMerchantName: Boolean): GiftCard {
        val stored = getCardForTransaction(giftCard.txId.bytes).find { it.index == giftCard.index }
        if (stored == null) {
            insertGiftCard(giftCard)
            return giftCard
        }
        val merged = stored.updatedWith(giftCard)
        if (keepMerchantName && stored.merchantName.isNotBlank()) merged.merchantName = stored.merchantName
        updateGiftCard(merged)
        return merged
    }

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

    /** The orders placed with [service] and paid at or after [since], in milliseconds. */
    @Query(
        """
        SELECT c.txId AS txId, MAX(c.note) AS orderId FROM gift_cards c
        JOIN transaction_metadata m ON m.txId = c.txId
        WHERE m.service = :service AND m.timestamp >= :since
        GROUP BY c.txId ORDER BY m.timestamp DESC
    """
    )
    fun observePaidOrders(service: String, since: Long): Flow<List<PaidGiftCardOrder>>

    @Query("SELECT EXISTS(SELECT 1 FROM transaction_metadata WHERE txId = :txId)")
    suspend fun hasMetadata(txId: TxId): Boolean

    /**
     * Records the refund the provider names, over another it named before. Not for a payment the wallet no
     * longer has, as an answer can arrive after a wallet reset. The reset clears the metadata of the payments
     * before the refunds, and keeps the gift cards.
     */
    @Transaction
    suspend fun recordRefund(paymentTxId: TxId, refundTxId: TxId) {
        if (!hasMetadata(paymentTxId)) return
        if (insertRefund(GiftCardRefund(paymentTxId, refundTxId)) == -1L) updateRefund(paymentTxId, refundTxId)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRefund(refund: GiftCardRefund): Long

    @Query(
        "UPDATE gift_card_refunds SET refundTxId = :refundTxId " +
            "WHERE paymentTxId = :paymentTxId AND refundTxId != :refundTxId"
    )
    suspend fun updateRefund(paymentTxId: TxId, refundTxId: TxId): Int

    @Query("SELECT * FROM gift_card_refunds WHERE paymentTxId = :paymentTxId")
    suspend fun getRefund(paymentTxId: TxId): GiftCardRefund?

    @Query("SELECT * FROM gift_card_refunds")
    suspend fun getRefunds(): List<GiftCardRefund>

    @Query("SELECT * FROM gift_card_refunds")
    fun observeRefunds(): Flow<List<GiftCardRefund>>

    @Query("UPDATE gift_card_refunds SET labeledTxId = :labeledTxId WHERE paymentTxId = :paymentTxId")
    suspend fun setRefundLabeled(paymentTxId: TxId, labeledTxId: TxId)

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
