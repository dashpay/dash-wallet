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

package de.schildbach.wallet.data

import de.schildbach.wallet.service.platform.sdk.CutoverTxSeamService
import de.schildbach.wallet.transactions.LockedTransaction
import de.schildbach.wallet.transactions.NeutralFilterAdapter
import de.schildbach.wallet.transactions.WalletTransactionFilter
import de.schildbach.wallet.transactions.toTxInfo
import de.schildbach.wallet.transactions.waitToMatchFilters
import de.schildbach.wallet.util.toCoin
import de.schildbach.wallet.util.toDash
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import org.bitcoinj.core.Address
import org.bitcoinj.core.Sha256Hash
import org.bitcoinj.script.ScriptPattern
import org.dash.wallet.common.WalletDataProvider
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.transactions.TransactionWrapper
import org.dash.wallet.common.transactions.TransactionWrapperFactory
import org.dash.wallet.common.transactions.TxInfo
import org.dash.wallet.common.transactions.filters.LockedTransaction as NeutralLockedTransaction
import org.dash.wallet.common.transactions.filters.TransactionFilter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Implements the neutral [WalletDataProvider] facade for feature/integration modules on top of
 * the wallet module's dashj-typed [WalletData]. All dashj/neutral conversions are concentrated
 * here; behavior mirrors the previous dashj-typed facade exactly.
 *
 * ## Post-cutover transaction reads
 *
 * Once the cutover is committed the dashj wallet is held/frozen — externally-received
 * transactions never reach it — so [observeTransactions], [getTransaction] and
 * [getTransactions] switch to the SDK-fed [CutoverTxSeamService]. The switch lives HERE, at
 * the seam: every feature/integration consumer (CrowdNode's signup/deposit state machine
 * first among them) inherits live data with zero feature-code changes. Routing is per-call/
 * reactive: pre-cutover (and after a rollback, and whenever the SDK feed is unavailable)
 * everything takes the unchanged dashj path.
 */
@Singleton
class WalletDataAdapter @Inject constructor(
    private val walletData: WalletData,
    // dagger.Lazy breaks the DI cycle DashPayConfig → WalletDataProvider →
    // WalletDataAdapter → CutoverTxSeamService → DashPayConfig; the seam
    // service is only dereferenced at call time, never at construction.
    private val txSeamServiceLazy: dagger.Lazy<CutoverTxSeamService>
) : WalletDataProvider {

    private val txSeamService: CutoverTxSeamService
        get() = txSeamServiceLazy.get()

    override val networkId: String
        get() = walletData.networkParameters.id

    @Suppress("DEPRECATION")
    override val walletLoaded: Boolean
        get() = walletData.wallet != null

    override fun freshReceiveAddressString(): String = walletData.freshReceiveAddress().toBase58()

    override fun currentReceiveAddressString(): String = walletData.currentReceiveAddress().toBase58()

    override fun freshReceiveAddressStringLive(): String =
        walletData.freshReceiveAddressLive().toBase58()

    override fun currentReceiveAddressStringLive(): String =
        walletData.currentReceiveAddressLive().toBase58()

    override fun reserveRefundAddressString(reservationId: String): String =
        walletData.reserveRefundAddress(reservationId).toBase58()

    override fun assignRefundAddress(reservationId: String, orderId: String): Boolean =
        walletData.assignRefundAddress(reservationId, orderId)

    override fun cancelRefundAddress(reservationId: String) = walletData.cancelRefundAddress(reservationId)

    override fun holdRefundAddress(address: String, orderId: String) = walletData.holdRefundAddress(address, orderId)

    override fun releaseRefundAddress(address: String, orderId: String) =
        walletData.releaseRefundAddress(address, orderId)

    override fun getWalletBalance(): Dash = walletData.getWalletBalance().toDash()

    override fun spendableUtxoCount(): Int = walletData.spendableUtxoCount()

    override fun observeWalletChanged(): Flow<Unit> = walletData.observeWalletChanged()

    override fun observeWalletReset(): Flow<Unit> = walletData.observeWalletReset()

    override fun observeEstimatedBalance(): Flow<Dash> = walletData.observeBalance().map { it.toDash() }

    override fun canAffordIdentityCreation(): Boolean = walletData.canAffordIdentityCreation()

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeTransactions(withConfidence: Boolean, vararg filters: TransactionFilter): Flow<TxInfo> {
        // Reactive cutover routing: activeState is synchronously false pre-cutover (the dashj
        // observer attaches immediately, byte-identical to before) and flips per DataStore
        // emission, so a rollback mid-observation switches live subscriptions back to dashj.
        return txSeamService.activeState.flatMapLatest { sdkFed ->
            if (sdkFed) {
                txSeamService.observeSdkTransactions(withConfidence, filters)
            } else {
                observeDashjTransactions(withConfidence, filters)
            }
        }
    }

    private fun observeDashjTransactions(withConfidence: Boolean, filters: Array<out TransactionFilter>): Flow<TxInfo> {
        // The filters must go INTO the observer (not be applied post-hoc): there they gate both
        // emission and confidence-listener registration, exactly like the old dashj-typed path.
        val dashjFilters = filters.map {
            NeutralFilterAdapter(it, walletData.transactionBag, walletData.networkParameters)
        }.toTypedArray<WalletTransactionFilter>()
        return walletData.observeTransactions(withConfidence, *dashjFilters)
            .map { it.toTxInfo(walletData.transactionBag, walletData.networkParameters) }
    }

    override fun getTransaction(txId: String): TxInfo? {
        // Post-cutover the SDK snapshot wins (live lock state; the held dashj wallet's is
        // frozen); the dashj lookup remains as the fallback for anything the SDK store does
        // not have — stale-but-real, never fabricated.
        txSeamService.sdkTxInfosOrNull()?.get(txId.lowercase())?.let { return it }
        return walletData.getTransaction(Sha256Hash.wrap(txId))
            ?.toTxInfo(walletData.transactionBag, walletData.networkParameters)
    }

    override fun getTransactions(vararg filters: TransactionFilter): Collection<TxInfo> {
        // Filter each TxInfo as it is converted so only the matches are retained: converting
        // the whole wallet into a list first keeps every TxInfo alive at once.
        val matches: (TxInfo) -> Boolean = { tx -> filters.isEmpty() || filters.any { it.matches(tx) } }
        val sdkTxs = txSeamService.sdkTxInfosOrNull()
        return if (sdkTxs != null) {
            // Post-cutover: the SDK-fed set, plus (dedup'd by txid) any held-dashj-wallet
            // transactions the SDK store never learned — history must never shrink across
            // the cutover. The SDK map is a LAZY store-backed view, so enumerate it ONCE
            // and dedup against a local id set instead of a per-dashj-tx containsKey probe.
            val sdkValues = sdkTxs.values.toList()
            val sdkIds = sdkValues.mapTo(HashSet()) { it.txId }
            val dashjOnly = walletData.getTransactions().asSequence()
                .filter { it.txId.toString() !in sdkIds }
                .map { it.toTxInfo(walletData.transactionBag, walletData.networkParameters) }
                .filter(matches)
            sdkValues.filter(matches) + dashjOnly
        } else {
            walletData.getTransactions().asSequence()
                .map { it.toTxInfo(walletData.transactionBag, walletData.networkParameters) }
                .filter(matches)
                .toList()
        }
    }

    override fun transactionSetFingerprint(): String = walletData.transactionSetFingerprint()

    override fun walletChangeCount(): Long = walletData.walletChangeCount()

    override fun wrapAllTransactions(vararg wrappers: TransactionWrapperFactory): Collection<TransactionWrapper> {
        return walletData.wrapAllTransactions(*wrappers)
    }

    override fun wrapMatchingTransactions(vararg wrappers: TransactionWrapperFactory): Collection<TransactionWrapper> {
        return walletData.wrapMatchingTransactions(*wrappers)
    }

    override fun attachOnWalletWipedListener(listener: suspend () -> Unit) =
        walletData.attachOnWalletWipedListener(listener)

    override fun detachOnWalletWipedListener(listener: suspend () -> Unit) =
        walletData.detachOnWalletWipedListener(listener)

    override fun observeTotalBalance(): Flow<Dash> = walletData.observeTotalBalance().map { it.toDash() }

    override suspend fun waitUntilLocked(txId: String) {
        // Post-cutover seam path FIRST: a bridged self-authored tx (an SDK send) also
        // exists in the held dashj wallet, but its confidence is FROZEN there — no
        // peergroup ever delivers it an IS-lock — so the held-wallet wait would sit
        // out any timeout even though the engine saw the lock within seconds (the
        // 2026-08-05 Maya mainnet field test: engine IS-lock in 1.6s, UI waited the
        // full 10s). The seam's TxInfo carries the live engine lock state, and the
        // current-state replay means an already-locked tx returns immediately.
        if (txSeamService.sdkTxInfosOrNull()?.get(txId.lowercase()) != null) {
            txSeamService
                .observeSdkTransactionsWithCurrentState(arrayOf(NeutralLockedTransaction(txId)))
                .first()
            return
        }
        // Pre-cutover (and anything the SDK store never learned): dashj confidence
        // semantics, byte-identical to before.
        val tx = walletData.getTransaction(Sha256Hash.wrap(txId))
        if (tx != null) {
            tx.waitToMatchFilters(LockedTransaction())
            return
        }
        // Fail closed rather than pretending the tx is locked: the tx exists nowhere.
        throw IllegalStateException("transaction $txId not found in wallet")
    }
}
