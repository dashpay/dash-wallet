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
 * The refund of a gift card order, as the provider names it. Recognized by the transaction it names only: an
 * order's refund address is shared with other orders and the Receive screen, so address and amount prove nothing
 * (https://github.com/dashpay/dash-wallet/issues/1885).
 */
@Entity(tableName = "gift_card_refunds")
data class GiftCardRefund(
    /** The transaction that paid for the order. */
    @PrimaryKey val paymentTxId: TxId,
    val refundTxId: TxId,
    /** The history row titled as this order's refund, so the title can be taken back if [refundTxId] changes. */
    val labeledTxId: TxId? = null
)
