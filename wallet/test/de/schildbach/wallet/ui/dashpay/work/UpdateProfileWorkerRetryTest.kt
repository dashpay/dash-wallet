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
package de.schildbach.wallet.ui.dashpay.work

import de.schildbach.wallet.service.platform.ProfileNotSentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

/**
 * [UpdateProfileWorker.retryingWhileNotSent]: a profile that was not sent is written again, a
 * bounded number of times, and nothing else is.
 *
 * The Kotlin SDK is the only writer of a profile, so "not sent" has no second client behind it,
 * and the retry on the More screen has no profile to send. Any other failure may have submitted
 * the profile.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateProfileWorkerRetryTest {

    @Test
    fun aProfileThatWasNotSent_isWrittenAgainAfterThePause_untilItIsSent() = runTest {
        var attempts = 0

        val result = UpdateProfileWorker.retryingWhileNotSent {
            attempts++
            if (attempts < 3) throw ProfileNotSentException("app wallet not bound to the SDK")
            "sent"
        }

        assertEquals("sent", result)
        assertEquals(3, attempts)
        assertEquals(2 * UpdateProfileWorker.NOT_SENT_RETRY_DELAY_MS, currentTime)
    }

    @Test
    fun aProfileThatIsNeverSent_isGivenUpAfterTheLastRetry_withItsLastFailure() = runTest {
        var attempts = 0
        val failures = mutableListOf<ProfileNotSentException>()

        try {
            UpdateProfileWorker.retryingWhileNotSent<Unit> {
                attempts++
                throw ProfileNotSentException("attempt $attempts").also { failures += it }
            }
            fail("a profile that was never sent must not be reported as sent")
        } catch (e: ProfileNotSentException) {
            assertSame(failures.last(), e)
        }

        assertEquals(1 + UpdateProfileWorker.MAX_NOT_SENT_RETRIES, attempts)
        assertEquals(
            UpdateProfileWorker.MAX_NOT_SENT_RETRIES * UpdateProfileWorker.NOT_SENT_RETRY_DELAY_MS,
            currentTime
        )
    }

    @Test
    fun aProfileThatMayHaveBeenSent_isNeverWrittenAgain() = runTest {
        // Anything but "not sent" may have submitted the profile.
        val failure = IllegalStateException("dapi unreachable")
        var attempts = 0

        try {
            UpdateProfileWorker.retryingWhileNotSent<Unit> {
                attempts++
                throw failure
            }
            fail("an unknown outcome must surface")
        } catch (e: IllegalStateException) {
            assertSame(failure, e)
        }

        assertEquals(1, attempts)
        assertEquals(0, currentTime)
    }

    @Test
    fun cancellation_isNotRetried() = runTest {
        var attempts = 0

        try {
            UpdateProfileWorker.retryingWhileNotSent<Unit> {
                attempts++
                throw CancellationException("stopped")
            }
            fail("cancellation must propagate")
        } catch (e: CancellationException) {
            assertEquals("stopped", e.message)
        }

        assertEquals(1, attempts)
    }
}
