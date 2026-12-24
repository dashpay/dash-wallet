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

package de.schildbach.wallet.service.platform.sdk

import android.content.Context
import de.schildbach.wallet.Constants
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.service.platform.work.PublishShieldedAddressWorker
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Enqueues the shielded address publish ([PublishShieldedAddressWorker]) whenever the wallet
 * has a registered identity with a confirmed username and the shielded flag is on (MO-1243):
 * at every launch (an existing username, the first launch after the update included; a
 * recorded success makes that pass local-only) and as soon as a new username is confirmed.
 * Started once per process, from the platform sync's SDK-engine kick after the bind pass.
 *
 * A flag or identity record it cannot read is retried after [retryDelayMs]; it never
 * enqueues on an unknown state. A wallet lookup or enqueue that fails is retried after
 * [retryDelayMs] too, until it succeeds or the eligibility changes. The work is keyed on the bound SDK wallet, so the scheduler
 * waits for exactly one bound wallet before it enqueues.
 */
/**
 * The id of the one wallet the current SDK wallet manager has loaded, waiting until there is
 * exactly one. Follows [generation] ([DashSdkService.walletManagerGeneration]), as
 * [SdkBlockchainStateService] does: a manager replaced by [DashSdkService.reloadWalletManager]
 * never emits again, so each generation subscribes to [currentWallets] of the manager running
 * then. A failure to get the manager throws (the caller retries).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun singleBoundWalletId(
    generation: Flow<Long>,
    currentWallets: suspend () -> Flow<Set<String>>
): String = generation
    .flatMapLatest { flow { emitAll(currentWallets()) } }
    .map { it.singleOrNull() }
    .filterNotNull()
    .first()

@Singleton
class ShieldedAddressPublishScheduler internal constructor(
    private val eligibility: () -> Flow<Pair<Boolean, String?>>,
    private val boundWalletId: suspend () -> String,
    private val network: String,
    /** Returns once WorkManager has stored the work; throws when it could not. */
    private val enqueue: suspend (ShieldedAddressPublishTarget) -> Unit,
    private val scope: CoroutineScope,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        dashPayConfig: DashPayConfig,
        identityConfig: BlockchainIdentityConfig,
        sdkService: DashSdkService
    ) : this(
        eligibility = {
            combine(
                dashPayConfig.observePreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED).map { it == true },
                identityConfig.observePublishableIdentity()
            ) { enabled, identity -> enabled to identity }
        },
        boundWalletId = {
            singleBoundWalletId(sdkService.walletManagerGeneration) {
                sdkService.startedWalletManager().wallets.map { it.keys }
            }
        },
        network = Constants.NETWORK_PARAMETERS.id,
        enqueue = { target -> PublishShieldedAddressWorker.enqueue(context, target) },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    )

    private var job: Job? = null

    /** Start observing; idempotent. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            eligibility()
                .distinctUntilChanged()
                .retryWhen { e, _ ->
                    if (e is CancellationException) throw e
                    log.warn("shielded address publish eligibility unreadable; retrying ({})", safeErrorSummary(e))
                    delay(retryDelayMs)
                    true
                }
                .collectLatest { (enabled, identityId) ->
                    if (!enabled || identityId == null) return@collectLatest
                    // Until it is enqueued: the eligibility flow does not emit again for this
                    // state. A new emission cancels this (collectLatest).
                    while (true) {
                        try {
                            val walletIdHex = boundWalletId()
                            log.info("enqueueing the shielded address publish")
                            enqueue(ShieldedAddressPublishTarget(network, walletIdHex, identityId))
                            break
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            log.warn("could not enqueue the shielded address publish; retrying ({})", safeErrorSummary(e))
                        }
                        delay(retryDelayMs)
                    }
                }
        }
    }

    /** Stop observing (tests). Enqueued work is WorkManager's and stays. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        private val log = LoggerFactory.getLogger(ShieldedAddressPublishScheduler::class.java)
        private const val DEFAULT_RETRY_DELAY_MS = 30_000L
    }
}
