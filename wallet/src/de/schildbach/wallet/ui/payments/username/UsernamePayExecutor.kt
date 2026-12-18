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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** The one private payment to a username the app sends at a time, as [UsernamePayExecutor] reports it. */
sealed interface UsernamePayExecution {
    data object Idle : UsernamePayExecution

    data class Sending(val request: ShieldedTipSendRequest) : UsernamePayExecution

    /** Terminal until the screen [UsernamePayExecutor.acknowledge]s it. */
    data class Finished(val request: ShieldedTipSendRequest, val result: ShieldedTipSendResult) : UsernamePayExecution
}

/**
 * App-lifetime owner of the send of a private payment to a username (MO-1247), as the
 * [de.schildbach.wallet.ui.payments.send.ExternalSendExecutor] is of the external send: the SDK
 * blocks for a ~30 s proof, so the send runs on the application scope, and leaving the screen,
 * rotating or backgrounding never cancels it. [state] is the single source of truth; any later
 * amount screen mirrors it.
 *
 * One send at a time, from submit until the outcome is acknowledged ([submit] refuses
 * meanwhile): stricter than one per recipient, and the SDK itself admits one tip per wallet.
 * One attempt per confirmation; nothing here retries.
 *
 * Process death needs no marker of its own: the SDK saves the tip's in-flight record before
 * its first dispatch and keeps it across a restart, so after a relaunch the tip review reports
 * the recipient unresolved and a send to them is refused (`ShieldedTipPending`) until a
 * shielded sync resolves it. Nothing restores a confirmation either (its plan and review are
 * never saved), so nothing can be resubmitted.
 *
 * Reset Wallet: a wipe listener ([forgetWalletState]) returns it to Idle under a new wallet
 * generation; a send of the wiped wallet that finishes afterwards publishes nothing.
 */
@Singleton
class UsernamePayExecutor internal constructor(
    private val send: suspend (ShieldedTipSendRequest) -> ShieldedTipSendResult,
    private val applicationScope: CoroutineScope
) {
    @Inject
    constructor(
        shieldedBalanceService: ShieldedBalanceService,
        walletData: WalletData,
        applicationScope: CoroutineScope
    ) : this({ shieldedBalanceService.sendShieldedTip(it) }, applicationScope) {
        walletData.attachOnWalletWipedListener { forgetWalletState() }
    }

    private val _state = MutableStateFlow<UsernamePayExecution>(UsernamePayExecution.Idle)
    val state: StateFlow<UsernamePayExecution> = _state.asStateFlow()

    /** Bumped by every wipe: a send of an earlier wallet publishes nothing. */
    private val generation = AtomicLong(0)

    /**
     * Start sending [request]. Refused (false) while another send runs or an outcome is not
     * acknowledged: the claim is atomic, so a second confirmation never reaches the SDK.
     */
    fun submit(request: ShieldedTipSendRequest): Boolean {
        val submittedIn = generation.get()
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
            try {
                result = if (generation.get() != submittedIn) {
                    ShieldedTipSendResult.NotSent(ShieldedTipNotSentReason.GENERIC)
                } else {
                    send(request)
                }
            } catch (e: CancellationException) {
                // The application scope is never cancelled in practice; if it is, the outcome
                // is unknown and stays "may have gone through".
                throw e
            } catch (e: Exception) {
                log.error("username payment threw; outcome unknown ({})", safeErrorSummary(e))
            } finally {
                log.info("username payment ({}) finished: {}", request.source, kindOf(result))
                val outcome = result
                _state.update {
                    if (generation.get() == submittedIn) UsernamePayExecution.Finished(request, outcome) else it
                }
            }
        }
        return true
    }

    /** The screen showed the outcome [execution]; the executor is free again. Any other state is left alone. */
    fun acknowledge(execution: UsernamePayExecution.Finished) {
        _state.compareAndSet(execution, UsernamePayExecution.Idle)
    }

    /** Reset Wallet: forget the wiped wallet's outcome; a send still finishing publishes nothing. */
    internal fun forgetWalletState() {
        generation.incrementAndGet()
        _state.value = UsernamePayExecution.Idle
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
