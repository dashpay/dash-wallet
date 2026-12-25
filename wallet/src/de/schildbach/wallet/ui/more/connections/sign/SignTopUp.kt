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

package de.schildbach.wallet.ui.more.connections.sign

import de.schildbach.wallet.service.platform.sdk.CORE_MIN_IDENTITY_TOP_UP_DUFFS
import de.schildbach.wallet.service.platform.sdk.CREDITS_PER_DUFF
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.NotSentReason
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendDestination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.dash.wallet.common.money.Dash
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What the identity lacks for a request, and which balances can pay it in. */
data class TopUpOffer(
    /** What the sheet says is missing. */
    val shortfall: Dash,
    /** What is paid in: the shortfall and a little more, because the fee is an estimate. */
    val amount: Dash,
    /** Only balances that can pay all of [amount] and their own fee, in the order they are offered. */
    val sources: List<TopUpSource>,
    /** An earlier top-up may still arrive, so this one could be paid on top of it. */
    val mayRepeat: Boolean = false
) {
    /** The balance chosen for the user, who has to choose when that could pay twice. */
    val preselected: SendBalance? get() = if (mayRepeat) null else sources.firstOrNull()?.balance
}

class TopUpSource(val balance: SendBalance, val available: Dash)

enum class TopUpResult {
    /** The credits are on the identity. */
    ARRIVED,

    /** Nothing was paid now: the identity had enough by then, for instance from an earlier top-up. */
    NOT_NEEDED,

    /** Nothing was spent. */
    NOT_SENT,

    /** It may have been paid; the credits have not arrived yet. */
    UNKNOWN
}

interface SignTopUp {
    /** What [identityId] lacks to pay [cost], or null when its [balance] covers it. */
    suspend fun offer(identityId: String, cost: SignCost, balance: BigInteger): TopUpOffer?

    /**
     * Pays [amount] in from [source] and waits until [identityId] holds [needed] credits.
     * [checkBeforePaying] throws when nothing may be paid any more; it is asked right before each payment,
     * because the balance is read first.
     */
    suspend fun pay(
        walletId: String,
        identityId: String,
        source: SendBalance,
        amount: Dash,
        needed: BigInteger,
        checkBeforePaying: suspend () -> Unit
    ): TopUpResult
}

/** What Platform keeps of a top-up, and room for a fee above the estimate. */
private const val MARGIN_CREDITS = 50_000_000L
private const val FEE_MARGIN_DIVISOR = 5L

internal fun topUpAmounts(cost: SignCost, balance: BigInteger): Pair<Dash, Dash>? {
    val missing = (cost.total - balance).takeIf { it.signum() > 0 } ?: return null
    val margin = BigInteger.valueOf(MARGIN_CREDITS) + cost.fee / BigInteger.valueOf(FEE_MARGIN_DIVISOR)
    val amount = maxOf(ceilToDuffs(missing + margin), CORE_MIN_IDENTITY_TOP_UP_DUFFS)
    return Dash(ceilToDuffs(missing)) to Dash(amount)
}

internal fun creditsOf(amount: Dash): BigInteger =
    BigInteger.valueOf(amount.duffs) * BigInteger.valueOf(CREDITS_PER_DUFF)

/** Amounts above what a [Dash] holds are more than any balance, so they saturate. */
internal fun ceilToDuffs(credits: BigInteger): Long {
    val perDuff = BigInteger.valueOf(CREDITS_PER_DUFF)
    return ((credits + perDuff - BigInteger.ONE) / perDuff).min(BigInteger.valueOf(Long.MAX_VALUE)).toLong()
}

@Singleton
class WalletSignTopUp @Inject constructor(
    private val sends: ExternalSendService,
    private val wallet: SignWallet,
    private val history: SignHistory
) : SignTopUp {
    private companion object {
        private val log = LoggerFactory.getLogger(WalletSignTopUp::class.java)
        val SOURCES = listOf(SendBalance.CORE, SendBalance.PLATFORM, SendBalance.SHIELDED)
        const val BALANCE_TIMEOUT_MS = 5_000L
        const val ARRIVAL_POLLS = 20
        const val ARRIVAL_POLL_MS = 2_000L
    }

    /** The credits each identity holds once its top-ups with an unknown result have arrived. */
    private val awaited = ConcurrentHashMap<String, BigInteger>()

    override suspend fun offer(identityId: String, cost: SignCost, balance: BigInteger): TopUpOffer? {
        stopAwaiting(identityId, balance)
        val (shortfall, amount) = topUpAmounts(cost, balance) ?: return null
        val sources = coroutineScope {
            SOURCES.map { async { sourceOrNull(it, amount) } }.awaitAll().filterNotNull()
        }
        return TopUpOffer(shortfall, amount, sources, mayRepeat = awaited.containsKey(identityId))
    }

    /** A balance or fee that is not known is not offered: the user could not count on it. */
    private suspend fun sourceOrNull(source: SendBalance, amount: Dash): TopUpSource? =
        withTimeoutOrNull(BALANCE_TIMEOUT_MS) {
            val balance = sends.observeBalance(source).first { it != null } ?: return@withTimeoutOrNull null
            val most = if (source == SendBalance.CORE) {
                sends.estimateFee(SendBalance.CORE, SendBalance.IDENTITY)?.let { balance - it.fee }
            } else {
                sends.maxSendable(source, SendBalance.IDENTITY)
            }
            TopUpSource(source, balance).takeIf { most != null && !most.isLessThan(amount) }
        }

    override suspend fun pay(
        walletId: String,
        identityId: String,
        source: SendBalance,
        amount: Dash,
        needed: BigInteger,
        checkBeforePaying: suspend () -> Unit
    ): TopUpResult {
        val result = payOnce(walletId, identityId, source, amount, needed, checkBeforePaying)
        when (result) {
            TopUpResult.UNKNOWN -> awaited.merge(identityId, needed, BigInteger::max)
            TopUpResult.ARRIVED, TopUpResult.NOT_NEEDED -> stopAwaiting(identityId, needed)
            // Says nothing about an earlier one.
            TopUpResult.NOT_SENT -> Unit
        }
        return result
    }

    /** [balance] is what the identity has now, at least. */
    private fun stopAwaiting(identityId: String, balance: BigInteger) {
        awaited.computeIfPresent(identityId) { _, credits -> credits.takeIf { balance < it } }
    }

    private suspend fun payOnce(
        walletId: String,
        identityId: String,
        source: SendBalance,
        amount: Dash,
        needed: BigInteger,
        checkBeforePaying: suspend () -> Unit
    ): TopUpResult {
        val before = wallet.balance(identityId)
        if (before != null && before >= needed) return TopUpResult.NOT_NEEDED
        checkBeforePaying()
        var result = send(walletId, identityId, source, amount)
        if (result == ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED)) {
            // An earlier top-up was finished instead of this one. Whether it is enough shows only once its
            // credits are there; until then another one could pay twice.
            val now = before?.let { awaitBalance(identityId) { it > before } } ?: return TopUpResult.UNKNOWN
            if (now >= needed) return TopUpResult.NOT_NEEDED
            checkBeforePaying()
            result = send(walletId, identityId, source, amount)
        }
        log.info("dashpay sign: top-up from {} ended as {}", source, result.javaClass.simpleName)
        if (result is ExternalSendResult.NotSent) return TopUpResult.NOT_SENT
        val hasArrived = awaitBalance(identityId) { it >= needed } != null
        if (source == SendBalance.PLATFORM && (hasArrived || result is ExternalSendResult.Sent)) {
            addToHistory(walletId, amount)
        }
        return if (hasArrived) TopUpResult.ARRIVED else TopUpResult.UNKNOWN
    }

    /** The money has moved already, so a row that cannot be written must not end the request. */
    private suspend fun addToHistory(walletId: String, amount: Dash) = try {
        history.addTopUp(walletId, amount)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("dashpay sign: could not record the top-up: {}", e.javaClass.simpleName)
    }

    private suspend fun send(walletId: String, identityId: String, source: SendBalance, amount: Dash) =
        sends.send(source, SendDestination.Identity(identityId), amount, isMax = false, expectedWalletIdHex = walletId)

    /** The first balance that is [enough]. The node that answers can be a block behind the one that took the top-up. */
    private suspend fun awaitBalance(identityId: String, enough: (BigInteger) -> Boolean): BigInteger? {
        repeat(ARRIVAL_POLLS) { attempt ->
            if (attempt > 0) delay(ARRIVAL_POLL_MS)
            wallet.balance(identityId)?.takeIf(enough)?.let { return it }
        }
        return null
    }
}
