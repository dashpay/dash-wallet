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

package org.dash.wallet.features.exploredash

import kotlinx.coroutines.Job
import kotlinx.coroutines.test.TestCoroutineScheduler

private const val CLEANUP_TIMEOUT_MS = 10_000L

/**
 * Cancels [jobs] and waits until each has completed, with every child, before a test resets Main.
 * A child that is cancelled while it waits on Dispatchers.IO (a lookup, a flowOn producer) still
 * resumes on the Main dispatcher to finish; if Main has been reset by then, the failure is reported
 * by a later test's runTest. Each wait round runs what is queued for a [scheduler]-driven Main
 * dispatcher; an unconfined one runs it in place and needs none.
 */
internal fun cancelAndAwait(jobs: List<Job>, scheduler: TestCoroutineScheduler? = null) {
    jobs.forEach { it.cancel() }
    val deadline = System.currentTimeMillis() + CLEANUP_TIMEOUT_MS
    while (jobs.any { !it.isCompleted }) {
        scheduler?.runCurrent()
        check(System.currentTimeMillis() < deadline) { "work still running after the test: $jobs" }
        Thread.sleep(5)
    }
}
