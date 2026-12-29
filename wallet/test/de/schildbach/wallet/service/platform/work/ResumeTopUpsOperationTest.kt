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

package de.schildbach.wallet.service.platform.work

import android.app.Application
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.Test

/**
 * The drain worker's unique-work policy: KEEP for the periodic sweep, whatever a caller asks for
 * otherwise (#1710 fourth review: External Send, and an own top-up with an unconfirmed outcome,
 * append, so a run that already passed their lock, or waits in retry backoff, cannot swallow it).
 */
class ResumeTopUpsOperationTest {

    @Test
    fun enqueue_keepsByDefault_andUsesThePolicyAskedFor() {
        val workManager = mockk<WorkManager>(relaxed = true)
        mockkStatic(WorkManager::class)
        try {
            every { WorkManager.getInstance(any()) } returns workManager
            val operation = ResumeTopUpsOperation(mockk<Application>(relaxed = true))
            operation.enqueue()
            verify { workManager.enqueueUniqueWork(ResumeTopUpsOperation.WORK_NAME, ExistingWorkPolicy.KEEP, any<androidx.work.OneTimeWorkRequest>()) }
            operation.enqueue(ExistingWorkPolicy.APPEND_OR_REPLACE)
            verify {
                workManager.enqueueUniqueWork(
                    ResumeTopUpsOperation.WORK_NAME,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    any<androidx.work.OneTimeWorkRequest>()
                )
            }
        } finally {
            unmockkStatic(WorkManager::class)
        }
    }
}
