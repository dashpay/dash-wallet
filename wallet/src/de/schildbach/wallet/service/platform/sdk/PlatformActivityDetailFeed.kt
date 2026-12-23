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

import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.NetworkParameters
import org.slf4j.LoggerFactory

/** What the Platform activity detail sheet shows at a given moment. */
sealed class PlatformActivityDetailState {
    /** The entry, as of the latest activity emission. */
    data class Shown(val detail: PlatformActivityDetail) : PlatformActivityDetailState()

    /**
     * Terminal: the entry cannot be shown (malformed key, no wallet became
     * ready, the entry disappeared, the wallet changed, it no longer maps to a
     * row, or the feed failed). The sheet closes. A failed entry is still shown
     * (status "Failed").
     */
    object Unavailable : PlatformActivityDetailState()
}

private val log = LoggerFactory.getLogger("PlatformActivityDetailFeed")

/** How long the sheet waits for a ready shielded wallet before giving up. */
internal const val PLATFORM_ACTIVITY_READY_WAIT_MS = 30_000L

/** Pause before the sheet re-reads after a failed store read. */
internal const val PLATFORM_ACTIVITY_READ_RETRY_MS = 5_000L

/** Debounce of the L1 display-write re-reads ([ShieldedHistoryRowSync]'s re-plan debounce). */
internal const val PLATFORM_ACTIVITY_REFRESH_DEBOUNCE_MS = 2_000L

/**
 * The live detail of the shielded-activity row [rowId]: follows the ACTIVE
 * wallet's activity feed so a pending entry flips to confirmed (or failed) in
 * place and a removed entry closes the sheet, re-resolving the counterparty
 * ownership (and, for an entry with no recorded amount, the note values; for one
 * paying an Orchard address, the wallet's own default addresses) on
 * every emission AND on every L1 display write ([refreshSignals], the
 * [de.schildbach.wallet.service.DisplayCacheRefreshBus] ticks
 * [ShieldedHistoryRowSync] re-plans on, debounced by [refreshDebounceMs]): an
 * own withdrawal whose Core payout lands changes no shielded entry, but turns
 * [CounterpartyOwnership.OWN_PAID_ON_CORE] — its row leaves the history and the
 * sheet closes the same way. Bound to the wallet of the first ready
 * snapshot; a wallet change or a not-ready emission after that ends the feed
 * with [PlatformActivityDetailState.Unavailable] (the entry belonged to that
 * wallet). A failed store read ([ShieldedStoreReadException]) keeps the last
 * shown state and retries after [readRetryDelayMs]; any other failure ends the
 * feed as unavailable. Never emits a detail built from partial data. Collect it off the
 * main thread (the ownership lookups read the SDK store).
 *
 * A private payment to a username is named by the app's record of whom it paid
 * ([tipRecipients], every record; matched by [tipRecipientFor], as History names its row). That
 * read fails closed: when it fails the entry is shown unnamed, never with a guessed name.
 */
@OptIn(kotlinx.coroutines.FlowPreview::class)
fun platformActivityDetailFeed(
    service: ShieldedBalanceService,
    rowId: String,
    readyWaitMs: Long = PLATFORM_ACTIVITY_READY_WAIT_MS,
    readRetryDelayMs: Long = PLATFORM_ACTIVITY_READ_RETRY_MS,
    params: NetworkParameters = de.schildbach.wallet.Constants.NETWORK_PARAMETERS,
    refreshSignals: Flow<Unit> = emptyFlow(),
    refreshDebounceMs: Long = PLATFORM_ACTIVITY_REFRESH_DEBOUNCE_MS,
    tipRecipients: suspend () -> List<ShieldedTipRecipient> = { emptyList() }
): Flow<PlatformActivityDetailState> = flow {
    val key = parseShieldedHistoryRowId(rowId)
    if (key == null) {
        emit(PlatformActivityDetailState.Unavailable)
        return@flow
    }
    val first = withTimeoutOrNull(readyWaitMs) {
        service.observeShieldedActivityOrNotReady().filterNotNull().first()
    }
    if (first == null) {
        emit(PlatformActivityDetailState.Unavailable)
        return@flow
    }
    val walletIdHex = first.walletIdHex
    val refreshes = refreshSignals.debounce(refreshDebounceMs).onStart { emit(Unit) }
    emitAll(
        combine(service.observeShieldedActivityOrNotReady(), refreshes) { snapshot, _ -> snapshot }
            .conflate()
            .transformWhile { snapshot ->
                val state = detailStateFor(service, snapshot, walletIdHex, key, params, tipRecipients)
                emit(state)
                state !is PlatformActivityDetailState.Unavailable
            }
    )
}
    // A failed ownership read is transient, not "unavailable": keep what is
    // shown (nothing is emitted) and re-run the feed after a pause.
    .retryWhen { cause, _ ->
        if (cause !is ShieldedStoreReadException) return@retryWhen false
        log.warn("shielded activity detail: store read failed; retrying")
        delay(readRetryDelayMs)
        true
    }
    .catch { t ->
        if (t is CancellationException) throw t
        log.warn("shielded activity detail feed failed ({})", t.javaClass.simpleName)
        emit(PlatformActivityDetailState.Unavailable)
    }
    .distinctUntilChanged()

private suspend fun detailStateFor(
    service: ShieldedBalanceService,
    snapshot: ShieldedActivitySnapshot?,
    walletIdHex: String,
    key: ShieldedActivityRowKey,
    params: NetworkParameters,
    tipRecipients: suspend () -> List<ShieldedTipRecipient>
): PlatformActivityDetailState {
    if (snapshot == null || !snapshot.walletIdHex.equals(walletIdHex, ignoreCase = true)) {
        return PlatformActivityDetailState.Unavailable
    }
    val entry = snapshot.entries.firstOrNull { it.accountIndex == key.accountIndex && it.id == key.entryIdHex }
        ?: return PlatformActivityDetailState.Unavailable
    val noteValues = if (entry.amountCredits <= 0) service.noteValuesByCmx(walletIdHex) else ShieldedNoteValues.EMPTY
    val ownShieldedAddress = if (paysOrchardAddress(entry)) service.ownShieldedDefaultAddress(walletIdHex) else null
    val identityShieldedAddresses =
        if (mayPayIdentityShielded(entry)) service.ownIdentityShieldedAddresses(walletIdHex) else emptyMap()
    val detail = platformActivityDetailOf(
        entry,
        service.counterpartyOwnership(walletIdHex, entry),
        counterpartyDisplayAddress(entry, params),
        noteValues,
        ownShieldedAddress,
        recordedTipRecipientOf(entry, tipRecipients),
        // A move between the wallet's own shielded accounts, as History shows it.
        ownShieldedAccountTransfers(snapshot.entries, ownShieldedAddress, identityShieldedAddresses)[
            shieldedHistoryRowId(entry.accountIndex, entry.id)
        ]
    ) ?: return PlatformActivityDetailState.Unavailable
    return PlatformActivityDetailState.Shown(detail)
}

/**
 * The recorded recipient of [entry] ([tipRecipientFor]), read only for a send History may name;
 * null when there is none or the read failed (fail closed: the sheet shows the address, as
 * before, never a wrong name).
 */
private suspend fun recordedTipRecipientOf(
    entry: ShieldedActivityEntry,
    tipRecipients: suspend () -> List<ShieldedTipRecipient>
): ShieldedTipRecipient? {
    if (!isNameableTipSend(entry) || entry.timestampMs <= 0) return null
    val records = try {
        tipRecipients()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("shielded activity detail: recipient read failed ({})", e.javaClass.simpleName)
        return null
    }
    return tipRecipientFor(entry, records.groupBy { it.addressHex })
}
