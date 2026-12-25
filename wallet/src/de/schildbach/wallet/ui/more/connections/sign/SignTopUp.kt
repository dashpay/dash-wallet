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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.dash.wallet.common.money.Dash
import org.slf4j.LoggerFactory
import java.math.BigInteger
import javax.inject.Inject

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

/**
 * Top-ups that were sent and not seen to arrive: the credits their identity holds once they have. Kept on
 * disk, because the wallet can be closed while one is on its way.
 */
interface AwaitedTopUps {
    /** Null also when the last one was sent more than a day ago: it does not arrive any more. */
    suspend fun awaited(identityId: String): BigInteger?

    /** Null when nothing is awaited any more. */
    suspend fun setAwaited(identityId: String, credits: BigInteger?)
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

class WalletSignTopUp @Inject constructor(
    private val sends: ExternalSendService,
    private val wallet: SignWallet,
    private val history: SignHistory,
    private val awaitedTopUps: AwaitedTopUps
) : SignTopUp {
    private companion object {
        private val log = LoggerFactory.getLogger(WalletSignTopUp::class.java)
        val SOURCES = listOf(SendBalance.CORE, SendBalance.PLATFORM, SendBalance.SHIELDED)
        const val BALANCE_TIMEOUT_MS = 5_000L
        const val ARRIVAL_POLLS = 20
        const val ARRIVAL_POLL_MS = 2_000L

        /** Shared, because each sheet has its own instance. */
        val sending = Mutex()
    }

    override suspend fun offer(identityId: String, cost: SignCost, balance: BigInteger): TopUpOffer? {
        stopAwaiting(identityId, balance)
        val (shortfall, amount) = topUpAmounts(cost, balance) ?: return null
        val sources = coroutineScope {
            SOURCES.map { async { sourceOrNull(it, amount) } }.awaitAll().filterNotNull()
        }
        return TopUpOffer(shortfall, amount, sources, mayRepeat = awaitedTopUps.awaited(identityId) != null)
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
        val before = wallet.balance(identityId)
        if (before != null && before >= needed) {
            stopAwaiting(identityId, before)
            return TopUpResult.NOT_NEEDED
        }
        var result = send(walletId, identityId, source, amount, needed, checkBeforePaying)
        if (result == ExternalSendResult.NotSent(NotSentReason.EARLIER_TOP_UP_COMPLETED)) {
            // An earlier top-up was finished instead of this one. Whether it is enough shows only once its
            // credits are there; until then another one could pay twice.
            val now = before?.let { awaitBalance(identityId) { it > before } }
            if (now == null) {
                await(identityId, needed)
                return TopUpResult.UNKNOWN
            }
            if (now >= needed) {
                stopAwaiting(identityId, now)
                return TopUpResult.NOT_NEEDED
            }
            result = send(walletId, identityId, source, amount, needed, checkBeforePaying)
        }
        log.info("dashpay sign: top-up from {} ended as {}", source, result.javaClass.simpleName)
        if (result is ExternalSendResult.NotSent) return TopUpResult.NOT_SENT
        val hasArrived = awaitBalance(identityId) { it >= needed } != null
        if (hasArrived) {
            stopAwaiting(identityId, needed)
        } else {
            // Again: the credits of another request can have settled the mark meanwhile.
            bestEffort("mark a top-up") { await(identityId, needed) }
        }
        if (source == SendBalance.PLATFORM && (hasArrived || result is ExternalSendResult.Sent)) {
            addToHistory(walletId, amount)
        }
        return if (hasArrived) TopUpResult.ARRIVED else TopUpResult.UNKNOWN
    }

    private suspend fun await(identityId: String, credits: BigInteger) {
        awaitedTopUps.setAwaited(identityId, maxOf(credits, awaitedTopUps.awaited(identityId) ?: credits))
    }

    /** [balance] is what the identity has now, at least. A mark that stays only warns once too often. */
    private suspend fun stopAwaiting(identityId: String, balance: BigInteger) = bestEffort("settle a top-up") {
        if (awaitedTopUps.awaited(identityId)?.let { it <= balance } == true) {
            awaitedTopUps.setAwaited(identityId, null)
        }
    }

    /** The money has moved already, so a row that cannot be written must not end the request. */
    private suspend fun addToHistory(walletId: String, amount: Dash) =
        bestEffort("record the top-up") { history.addTopUp(walletId, amount) }

    private suspend fun bestEffort(what: String, block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("dashpay sign: could not {}: {}", what, e.javaClass.simpleName)
    }

    /**
     * Marked before it is sent, so that a wallet closed meanwhile still knows of it. One at a time, because
     * two requests of an identity share its mark; the service refuses a second send as well.
     */
    private suspend fun send(
        walletId: String,
        identityId: String,
        source: SendBalance,
        amount: Dash,
        needed: BigInteger,
        checkBeforePaying: suspend () -> Unit
    ): ExternalSendResult {
        if (!sending.tryLock()) return ExternalSendResult.NotSent(NotSentReason.IN_PROGRESS)
        try {
            val earlier = awaitedTopUps.awaited(identityId)
            await(identityId, needed)
            try {
                checkBeforePaying()
            } catch (e: Exception) {
                unmark(identityId, earlier)
                throw e
            }
            val destination = SendDestination.Identity(identityId)
            val result = sends.send(source, destination, amount, isMax = false, expectedWalletIdHex = walletId)
            if (result is ExternalSendResult.NotSent) unmark(identityId, earlier)
            return result
        } finally {
            sending.unlock()
        }
    }

    private suspend fun unmark(identityId: String, earlier: BigInteger?) =
        bestEffort("unmark a top-up") { awaitedTopUps.setAwaited(identityId, earlier) }

    /** The first balance that is [enough]. The node that answers can be a block behind the one that took the top-up. */
    private suspend fun awaitBalance(identityId: String, enough: (BigInteger) -> Boolean): BigInteger? {
        repeat(ARRIVAL_POLLS) { attempt ->
            if (attempt > 0) delay(ARRIVAL_POLL_MS)
            wallet.balance(identityId)?.takeIf(enough)?.let { return it }
        }
        return null
    }
}
