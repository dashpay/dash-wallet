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

package org.dash.wallet.common.data.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import org.dash.wallet.common.data.TxId

/**
 * Where a gift card order is refunded, and the refund once it is known. Written with the order's cards,
 * before the payment [paymentTxId] is sent, so a refund can be recognized without asking the provider.
 */
@Entity(tableName = "gift_card_refunds")
data class GiftCardRefund(
    @PrimaryKey val paymentTxId: TxId,
    /**
     * The address of this wallet the order gave the provider. Orders can share one, see [amountDuffs].
     * Null when it isn't known; then only a refund the provider names is recognized.
     */
    val address: String?,
    /** What the order was paid, in duffs: a refund is this amount less a network fee. Null like [address]. */
    val amountDuffs: Long?,
    /** The refund: matched by address and amount, or named by the provider, see [isNamed]. */
    val refundTxId: TxId? = null,
    /** The provider named [refundTxId], which is final. A matched one is withdrawn if another payment fits too. */
    val isNamed: Boolean = false,
    /** The history row titled as this order's refund, so the title can be taken back if [refundTxId] changes. */
    val labeledTxId: TxId? = null
) {
    /** Leaves out the address and the amount. */
    override fun toString(): String =
        "GiftCardRefund(paymentTxId=$paymentTxId, refundTxId=$refundTxId, isNamed=$isNamed, " +
            "labeledTxId=$labeledTxId)"
}
