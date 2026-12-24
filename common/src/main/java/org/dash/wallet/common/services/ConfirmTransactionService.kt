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
package org.dash.wallet.common.services

import androidx.fragment.app.FragmentActivity
import org.dash.wallet.common.money.Coin
import org.dash.wallet.common.money.ExchangeRate
import org.dash.wallet.common.data.entity.ExchangeRate as ExchangeRateEntity
import org.dash.wallet.common.data.entity.usableRateOrNull

interface ConfirmTransactionService {
    suspend fun showTransactionDetailsPreview(
        activity: FragmentActivity,
        address: String,
        amount: String,
        exchangeRate: ExchangeRate?,
        fee: String,
        total: String,
        payeeName: String? = null,
        payeeVerifiedBy: String? = null,
        buttonText: String? = null
    ): Boolean

    /**
     * Neutral counterpart of [showTransactionDetailsPreview] taking the app's
     * [ExchangeRateEntity] instead of a dashj rate, for modules that don't depend on dashj.
     */
    suspend fun showTransactionDetailsPreview(
        activity: FragmentActivity,
        address: String,
        amount: String,
        exchangeRate: ExchangeRateEntity?,
        fee: String,
        total: String,
        payeeName: String? = null,
        payeeVerifiedBy: String? = null,
        buttonText: String? = null
    ): Boolean = showTransactionDetailsPreview(
        activity,
        address,
        amount,
        usableRateOrNull(exchangeRate)?.let { ExchangeRate(Coin.COIN, it) },
        fee,
        total,
        payeeName,
        payeeVerifiedBy,
        buttonText
    )
}
