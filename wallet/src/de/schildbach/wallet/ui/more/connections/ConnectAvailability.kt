/*
 * Copyright 2026 Dash Core Group.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package de.schildbach.wallet.ui.more.connections

import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.SdkL1SendService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DashConnect needs Platform protocol version 14: key funding limits and expiry, contract-group
 * bounds, remaining-budget queries and the AppConnect response contract all arrive with it. Only a
 * version the network reported counts: the read passed to [isAvailable] must return null when the
 * network did not answer, never a version the SDK started with.
 *
 * DashConnect runs on the Kotlin SDK only, so it also needs the SDK to own the wallet: the
 * cutover. See [isEnabled].
 */
object ConnectAvailability {
    const val MIN_PROTOCOL_VERSION = 14
    const val VERSION_TOO_OLD_ERROR = "DashConnect requires Platform protocol version $MIN_PROTOCOL_VERSION"
    const val VERSION_UNKNOWN_ERROR = "Cannot check the Platform version. Check your connection and try again."

    /** The highest version the network reported in this process; 0 until one was read. */
    private val reportedVersion = MutableStateFlow(0)

    /** This build and device can run DashConnect; the network may still be too old for it. */
    val isSupported: Boolean
        get() = Constants.SUPPORTS_PLATFORM && Constants.SUPPORTS_CONNECT

    // ---------------------------------------------------------------------------------------
    // CUTOVER GATE. Temporary: delete this section (and ConnectCutoverGate, its one call in
    // WalletApplication.onCreate, and the not-supported-yet toast) when the cutover is removed or
    // simplified. Every DashConnect entry point asks [isEnabled] or [awaitEnabled]: the Tools row
    // (through [availability]), every scan path and MainActivity.handleIntent.
    // ---------------------------------------------------------------------------------------

    /**
     * Whether the cutover is committed, as last read: null until the first read and whenever the
     * stored state cannot be read. Null keeps DashConnect off (fail closed).
     */
    private val cutoverCommitted = MutableStateFlow<Boolean?>(null)
    private val cutoverBound = AtomicBoolean(false)

    /** Starts following [committed] (once per process; a later call does nothing). */
    fun bindCutoverState(scope: CoroutineScope, committed: () -> Flow<Boolean?>) {
        if (!cutoverBound.compareAndSet(false, true)) return
        scope.launch {
            committed()
                .catch { error ->
                    if (error is CancellationException) throw error
                    org.slf4j.LoggerFactory.getLogger(ConnectAvailability::class.java)
                        .warn("Cannot follow the cutover state; DashConnect stays off", error)
                    emit(null)
                }
                .collect { cutoverCommitted.value = it }
        }
    }

    /**
     * DashConnect may run: this build supports it and the cutover is committed. Before the cutover
     * a scanned DashConnect code is an unrecognised QR code and an opened link is not routed.
     * Synchronous, for the scan paths; an unknown state answers false.
     */
    val isEnabled: Boolean
        get() = isSupported && cutoverCommitted.value == true

    /** [isEnabled] as it changes, for a screen that classified input while it was still off. */
    val enabled: Flow<Boolean> = cutoverCommitted.map { isSupported && it == true }.distinctUntilChanged()

    /**
     * [isEnabled], waiting up to [timeoutMs] for the first read of the cutover state, for an
     * entry point that can run before it is known (a link that cold-starts the app). Still unknown
     * then: false.
     */
    suspend fun awaitEnabled(timeoutMs: Long = CUTOVER_READ_TIMEOUT_MS): Boolean {
        if (!isSupported) return false
        return withTimeoutOrNull(timeoutMs) { cutoverCommitted.first { it != null } } == true
    }

    private const val CUTOVER_READ_TIMEOUT_MS = 5_000L

    internal fun setCutoverForTest(committed: Boolean?) {
        cutoverCommitted.value = committed
    }

    // --------------------------------------------------------------------- end of cutover gate

    /** Whether DashConnect can be offered, as far as the versions read so far tell. */
    val availability: Flow<Boolean> = combine(reportedVersion, cutoverCommitted) { version, committed ->
        isSupported && committed == true && version >= MIN_PROTOCOL_VERSION
    }.distinctUntilChanged()

    /**
     * Asks the network for its protocol version unless it already reported one new enough. Null when
     * the network did not answer, so the caller can offer a retry instead of calling the network too old.
     * False before the cutover.
     */
    suspend fun isAvailable(readProtocolVersion: suspend () -> Int?): Boolean? {
        if (!isSupported || !awaitEnabled()) return false
        if (reportedVersion.value >= MIN_PROTOCOL_VERSION) return true
        val version = readProtocolVersion()
        // An overlapping probe may have read a newer version first, even when this one failed; answer
        // with the one kept.
        val kept = reportedVersion.updateAndGet { maxOf(it, version ?: 0) }
        // The cutover may have become unknown or uncommitted while the read suspended.
        if (!isEnabled) return false
        return if (kept >= MIN_PROTOCOL_VERSION) true else version?.let { false }
    }

    internal fun resetForTest() {
        reportedVersion.value = 0
        cutoverCommitted.value = null
    }
}

/**
 * Feeds [ConnectAvailability]'s cutover gate from the persisted cutover state. Part of the cutover
 * gate: delete with it.
 */
@Singleton
class ConnectCutoverGate @Inject constructor(
    private val applicationScope: CoroutineScope,
    private val sdkL1SendService: dagger.Lazy<SdkL1SendService>
) {
    fun bind() {
        // Unknown (an unreadable store) arrives as null and keeps DashConnect off.
        ConnectAvailability.bindCutoverState(applicationScope) { sdkL1SendService.get().cutoverCommittedFlow() }
    }
}
