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

package de.schildbach.wallet.service.platform

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Serializes the wallet's writes of its own DashPay profile document, so two of them never
 * interleave a read-modify-write against Platform:
 * - Edit Profile ([PlatformDocumentBroadcastService.broadcastUpdatedProfile]), its whole write
 *   including the dashj fallback and the local reconcile;
 * - the automatic shielded address publish
 *   ([de.schildbach.wallet.service.platform.sdk.ShieldedAddressPublisher]), from its profile
 *   read through its write, its verification and its local reconcile (MO-1243).
 *
 * Process-wide; not reentrant: a holder must not call the other writer.
 *
 * Lock order: this lock is taken BEFORE a shared hold of the wallet wipe barrier
 * ([de.schildbach.wallet.payments.FundingSelectionLock]), never while holding one: the publish
 * takes this lock, then the shared hold, around its read, write and reconcile. Edit Profile takes
 * only this lock. A shared hold never waits for another one, and a wipe cancels the holds and
 * waits for them to drain without taking this lock, so none of the three can wait in a cycle.
 */
@Singleton
class DashPayProfileWriteLock @Inject constructor() {
    private val mutex = Mutex()

    /** Whether a profile write holds the lock now (tests and diagnostics). */
    val isLocked: Boolean get() = mutex.isLocked

    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}
