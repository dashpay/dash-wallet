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

package de.schildbach.wallet.ui.payments.username

import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.safeErrorSummary
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.payments.send.DashPayConfigInFlightMarker
import de.schildbach.wallet.ui.payments.send.ExternalSendInFlightMarker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** The one private payment to a username the app sends at a time, as [UsernamePayExecutor] reports it. */
sealed interface UsernamePayExecution {
    /** The in-flight marker of a previous process is still being read; nothing can be sent yet. */
    data object Restoring : UsernamePayExecution

    data object Idle : UsernamePayExecution

    data class Sending(val request: ShieldedTipSendRequest) : UsernamePayExecution

    /**
     * Terminal until the screen [UsernamePayExecutor.acknowledge]s it. [finishedAtMs]: when the
     * SDK answered (the success screen's date for a Sent outcome).
     */
    data class Finished(
        val request: ShieldedTipSendRequest,
        val result: ShieldedTipSendResult,
        val finishedAtMs: Long = 0L
    ) : UsernamePayExecution

    /**
     * A previous process died with a payment possibly submitted, or its outcome unacknowledged,
     * or the marker could not be read: "may have gone through, check your history". Terminal
     * until acknowledged.
     */
    data object InterruptedByRestart : UsernamePayExecution

    /** An outcome was acknowledged and its marker is being cleared; nothing new can be sent until then. */
    data object Acknowledging : UsernamePayExecution
}

/**
 * App-lifetime owner of the send of a private payment to a username (MO-1247), with the
 * contract of [de.schildbach.wallet.ui.payments.send.ExternalSendExecutor] and
 * [de.schildbach.wallet.ui.payments.internal.InternalTransferExecutor]: the SDK blocks for a
 * ~30 s proof, so the send runs on the application scope (leaving the screen, rotating or
 * backgrounding never cancels it); one payment per confirmation, and one at a time from submit
 * until its outcome is acknowledged ([submit] refuses meanwhile: stricter than one per
 * recipient, and the SDK itself admits one tip per wallet). Nothing here retries.
 *
 * Process death: the same durable in-flight marker as its siblings
 * ([DashPayConfig.USERNAME_PAY_IN_FLIGHT], through [DashPayConfigInFlightMarker]) is written
 * before the request reaches the SDK (a failed write sends nothing), cleared right away only on
 * Not sent, and otherwise kept until the user acknowledges the outcome. A fresh process that
 * finds it set (or cannot read it) starts in [UsernamePayExecution.InterruptedByRestart], so the
 * restored amount screen warns that the payment may have gone through before it can pay again,
 * even once the SDK's own in-flight record of the tip (which refuses a second tip to the
 * recipient while it is unresolved) has resolved.
 *
 * Reset Wallet: a wipe listener ([forgetWalletState]) returns it to Idle under a new wallet
 * generation; a send of the wiped wallet that finishes afterwards publishes nothing and touches
 * no marker.
 */
@Singleton
class UsernamePayExecutor internal constructor(
    private val send: suspend (ShieldedTipSendRequest) -> ShieldedTipSendResult,
    private val marker: ExternalSendInFlightMarker,
    private val applicationScope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis
) {
    @Inject
    constructor(
        shieldedBalanceService: ShieldedBalanceService,
        dashPayConfig: DashPayConfig,
        walletData: WalletData,
        applicationScope: CoroutineScope
    ) : this(
        { shieldedBalanceService.sendShieldedTip(it) },
        DashPayConfigInFlightMarker(dashPayConfig, DashPayConfig.USERNAME_PAY_IN_FLIGHT),
        applicationScope
    ) {
        walletData.attachOnWalletWipedListener { forgetWalletState() }
    }

    private val _state = MutableStateFlow<UsernamePayExecution>(UsernamePayExecution.Restoring)
    val state: StateFlow<UsernamePayExecution> = _state.asStateFlow()

    /** Bumped by every wipe: a send (or restore) of an earlier wallet publishes nothing and touches no marker. */
    private val generation = AtomicLong(0)

    init {
        applicationScope.launch {
            val restoredIn = generation.get()
            val interrupted = try {
                marker.isSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn(
                    "username payment in-flight marker unreadable; assuming a payment may have gone through ({})",
                    safeErrorSummary(e)
                )
                true
            }
            if (interrupted) log.warn("username payment: a previous process may have left a payment in flight")
            _state.update {
                if (it == UsernamePayExecution.Restoring && generation.get() == restoredIn) {
                    if (interrupted) UsernamePayExecution.InterruptedByRestart else UsernamePayExecution.Idle
                } else {
                    it
                }
            }
        }
    }

    /**
     * Start sending [request]. Refused (false) unless Idle: while another send runs, an outcome
     * is unacknowledged, or the previous process's marker is not read yet. The claim is atomic,
     * so a second confirmation never reaches the SDK.
     */
    fun submit(request: ShieldedTipSendRequest): Boolean {
        // Read BEFORE the claim: a wipe from here on is seen by isCurrent().
        val submittedIn = generation.get()

        fun isCurrent() = generation.get() == submittedIn
        var accepted = false
        _state.update { current ->
            if (current == UsernamePayExecution.Idle) {
                accepted = true
                UsernamePayExecution.Sending(request)
            } else {
                accepted = false
                current
            }
        }
        if (!accepted) {
            log.warn("username payment refused: a previous one is still running or unacknowledged")
            return false
        }
        applicationScope.launch {
            var result: ShieldedTipSendResult = ShieldedTipSendResult.MayHaveGoneThrough
            var marked = false
            try {
                if (!isCurrent()) {
                    // The wallet was wiped before anything was handed to the SDK.
                    result = ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
                    return@launch
                }
                try {
                    marker.set()
                    marked = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Nothing handed to the SDK: provably nothing sent.
                    log.warn("username payment: could not record the in-flight marker; not sent ({})", safeErrorSummary(e))
                    result = ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
                }
                if (marked && !isCurrent()) {
                    // A wipe ran while the marker was written: nothing is sent, and the marker is
                    // left alone (it may already be the next wallet's), as the siblings do.
                    marked = false
                    result = ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
                }
                if (marked) result = send(request)
            } catch (e: CancellationException) {
                // The application scope is never cancelled in practice; if it is, the outcome
                // is unknown and stays "may have gone through".
                throw e
            } catch (e: Exception) {
                log.error("username payment threw; outcome unknown ({})", safeErrorSummary(e))
            } finally {
                log.info("username payment ({}) finished: {}", request.source, kindOf(result))
                if (!isCurrent()) {
                    log.warn("username payment: finished after a wallet wipe; outcome dropped")
                } else {
                    // Only Not sent clears here, BEFORE the outcome is published; Sent and an
                    // unknown outcome keep the restart protection until acknowledged.
                    if (marked && result is ShieldedTipSendResult.NotSent) {
                        withContext(NonCancellable) { clearMarker() }
                    }
                    val outcome = result
                    val finishedAtMs = clock()
                    _state.update {
                        if (isCurrent()) UsernamePayExecution.Finished(request, outcome, finishedAtMs) else it
                    }
                }
            }
        }
        return true
    }

    /**
     * The screen showed [execution] (a [UsernamePayExecution.Finished] or
     * [UsernamePayExecution.InterruptedByRestart]); any other current state is left alone. A Not
     * sent (marker already cleared) becomes Idle at once; any other outcome is claimed
     * ([UsernamePayExecution.Acknowledging]) so only one acknowledgement clears the marker, and
     * becomes Idle only after the clear, so it can never race a new send's marker.
     */
    fun acknowledge(execution: UsernamePayExecution) {
        val needsClear = when (execution) {
            is UsernamePayExecution.Finished -> execution.result !is ShieldedTipSendResult.NotSent
            UsernamePayExecution.InterruptedByRestart -> true
            else -> return
        }
        if (!needsClear) {
            _state.compareAndSet(execution, UsernamePayExecution.Idle)
            return
        }
        val acknowledgedIn = generation.get()
        if (!_state.compareAndSet(execution, UsernamePayExecution.Acknowledging)) return
        applicationScope.launch {
            // After a wipe the marker is the wipe's (cleared) or the next wallet's: left alone.
            if (generation.get() == acknowledgedIn) clearMarker()
            _state.compareAndSet(UsernamePayExecution.Acknowledging, UsernamePayExecution.Idle)
        }
    }

    /**
     * Reset Wallet (a wallet-wipe listener): forget the wiped wallet's outcome, an interruption
     * by restart included. Bumps the generation first, then clears the marker (a send may have
     * written it after the wipe cleared the configs), then Idle.
     */
    internal suspend fun forgetWalletState() {
        generation.incrementAndGet()
        clearMarker()
        _state.value = UsernamePayExecution.Idle
        log.info("username payment: state reset for a wallet wipe")
    }

    private suspend fun clearMarker() {
        try {
            marker.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Left set: the next process warns once more (conservative).
            log.warn("username payment: could not clear the in-flight marker ({})", safeErrorSummary(e))
        }
    }

    private fun kindOf(result: ShieldedTipSendResult): String = when (result) {
        ShieldedTipSendResult.Sent -> "Sent"
        is ShieldedTipSendResult.NotSent -> "NotSent(${result.reason})"
        ShieldedTipSendResult.MayHaveGoneThrough -> "MayHaveGoneThrough"
    }

    private companion object {
        private val log = LoggerFactory.getLogger(UsernamePayExecutor::class.java)
    }
}
