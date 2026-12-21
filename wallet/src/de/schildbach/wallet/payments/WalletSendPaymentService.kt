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

package de.schildbach.wallet.payments

import org.bitcoinj.core.Address
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.wallet.CoinSelector
import org.bitcoinj.wallet.SendRequest
import org.bitcoinj.wallet.Wallet
import org.dash.wallet.common.services.PaymentRecoveryMetadata
import org.dash.wallet.common.services.SendPaymentService
import org.dash.wallet.common.services.WalletSession
import java.util.function.Predicate

/**
 * Dashj-typed payment service surface for wallet-module consumers — the former dashj half of
 * `org.dash.wallet.common.services.SendPaymentService`, unchanged. Feature/integration modules
 * use the neutral [SendPaymentService] instead.
 */
interface WalletSendPaymentService : SendPaymentService {
    /**
     * Pays [amount] to [address] and returns the transaction's id. After the cutover the SDK
     * makes the payment and nothing is committed into the dashj wallet, so there is no dashj
     * transaction to return.
     */
    suspend fun sendCoins(
        address: Address,
        amount: Coin,
        coinSelector: CoinSelector? = null,
        emptyWallet: Boolean = false,
        canSendLockedOutput: Predicate<TransactionOutput>? = null,
        /** The wallet the payment was confirmed on; refused once it is wiped. Null: the installed one. */
        originWallet: Wallet? = null
    ): Sha256Hash

    suspend fun estimateNetworkFee(
        address: Address,
        amount: Coin,
        emptyWallet: Boolean = false
    ): TransactionDetails

    data class TransactionDetails(
        val fee: String,
        val amountToSend: Coin,
        val totalAmount: String
    )

    /**
     * The wallet [session] was taken on, or null for no session. Refused, with nothing sent, when
     * that wallet has been wiped or replaced since.
     *
     * @throws IllegalStateException when that wallet is no longer the installed one
     */
    fun walletOf(session: WalletSession?): Wallet?

    /** The dashj-typed twin of the neutral `payWithDashUrl` (returns the live transaction). */
    suspend fun payWithDashUrlTx(
        dashUri: String,
        serviceName: String?,
        recovery: PaymentRecoveryMetadata? = null,
        session: WalletSession? = null,
        onTransactionCreated: (suspend (String) -> Unit)? = null
    ): Transaction
}
