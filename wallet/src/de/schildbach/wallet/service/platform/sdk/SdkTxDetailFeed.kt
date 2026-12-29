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

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** First wait between reads while the SDK store does not hold the transaction yet. */
internal val SDK_TX_DETAIL_FIRST_POLL: Duration = 1.seconds

/** Longest wait between reads while the SDK store does not hold the transaction yet. */
internal val SDK_TX_DETAIL_MAX_POLL: Duration = 15.seconds

/**
 * The live SDK detail of one Core transaction, for a sheet that reads the SDK rather than
 * the frozen dashj wallet after the cutover.
 *
 * Reads [load] at once, again on every [refreshSignals] tick (the transaction's own display
 * row changing: the engine's IS lock or block flips it, and the SDK pipeline inserts it), and,
 * while its latest read found nothing, also on a timer that starts at [firstPoll] and doubles up
 * to [maxPoll]. So a sheet opened before the SDK has recorded a fresh send fills in when the row
 * lands instead of staying blank, a read that failed after a signal is retried rather than left
 * stale until the next signal, and a missed signal costs at most one poll. The first detail
 * found is also read once more after [firstPoll], in case a change landed before the signals'
 * collector subscribed. A detail whose outgoing recipients are withheld only because an own
 * output's TXO row has not landed ([SdkTxDetail.recipientsPendingMirror]) is still pending: it is
 * emitted, but polled on the same backoff until a read shows the recipients. So is a detail whose
 * asset-lock kind ([SdkTxDetail.assetLockKindUnread]) or lock recipient
 * ([SdkTxDetail.lockRecipientUnread]) could not be read: an unread kind keeps the kind already
 * shown, and an unread kind or recipient keeps the recipient already shown, meanwhile.
 *
 * [shown] is the detail the sheet already shows when the feed starts (published from another
 * read), or null: it is what an unread first read keeps, and the first read is emitted only when
 * it differs from it. Emits only details [load] found, and only when one differs from the last
 * emitted: a later null (a failed read, a removed row) keeps what is shown. Never completes on its
 * own; collect it in the scope of the sheet, off the main thread ([load] reads the SDK store).
 */
fun sdkTxDetailFeed(
    load: suspend () -> SdkTxDetail?,
    refreshSignals: Flow<Unit>,
    firstPoll: Duration = SDK_TX_DETAIL_FIRST_POLL,
    maxPoll: Duration = SDK_TX_DETAIL_MAX_POLL,
    shown: SdkTxDetail? = null
): Flow<SdkTxDetail> = channelFlow {
    val wake = Channel<Unit>(Channel.CONFLATED)
    launch { refreshSignals.collect { wake.trySend(Unit) } }
    var last: SdkTxDetail? = shown
    var poll = firstPoll
    // The signals' collector may subscribe after a change already landed: the first detail
    // found is read once more after [firstPoll], whatever the signals say.
    var reconciled = false
    while (true) {
        val loaded = load()
        // What could not be read this time keeps what is already shown: the shown kind for an
        // unread kind (never the read's fallback over it; a kind that was read wins), a shield
        // lock of the same kind, and the identity of an identity send (someone else's or
        // undecided: a read can move it between the two).
        val previous = last
        val detail = if (loaded != null && previous != null &&
            (loaded.assetLockKindUnread || loaded.lockRecipientUnread)
        ) {
            val kind = if (loaded.assetLockKindUnread) {
                previous.assetLockKind ?: loaded.assetLockKind
            } else {
                loaded.assetLockKind
            }
            loaded.copy(
                assetLockKind = kind,
                shieldLock = loaded.shieldLock ?: previous.shieldLock?.takeIf { previous.assetLockKind == kind },
                identityRecipient = loaded.identityRecipient ?: previous.identityRecipient?.takeIf {
                    previous.assetLockKind?.isIdentitySend == true && kind?.isIdentitySend == true
                }
            )
        } else {
            loaded
        }
        if (detail != null && detail != last) {
            last = detail
            send(detail)
        }
        if (detail == null || detail.recipientsPendingMirror || detail.lockRecipientUnread ||
            detail.assetLockKindUnread
        ) {
            withTimeoutOrNull(poll) { wake.receive() }
            poll = minOf(poll * 2, maxPoll)
        } else if (!reconciled) {
            reconciled = true
            poll = firstPoll
            withTimeoutOrNull(firstPoll) { wake.receive() }
        } else {
            poll = firstPoll
            wake.receive()
        }
    }
}
