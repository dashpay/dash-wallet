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

import de.schildbach.wallet.service.platform.ContactRequestNotSentException
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which failed sends [SendContactRequestWorker] makes again. The Kotlin SDK is the only writer of
 * a contact request, so a send that submitted nothing has no second client behind it: unless the
 * work tries again, the request is lost (the one to an inviter is enqueued once, with no screen
 * showing its failure).
 */
class SendContactRequestWorkerRetryTest {

    private val notSent = ContactRequestNotSentException("app wallet not bound to the SDK")

    @Test
    fun `a request that was not sent is made again, a bounded number of times`() {
        assertTrue("the first attempt retries", SendContactRequestWorker.retriesFailedSend(notSent, 0))
        assertTrue(
            SendContactRequestWorker.retriesFailedSend(notSent, SendContactRequestWorker.MAX_NOT_SENT_RETRIES - 1)
        )
        assertFalse(
            "a lasting refusal fails the request instead of retrying forever",
            SendContactRequestWorker.retriesFailedSend(notSent, SendContactRequestWorker.MAX_NOT_SENT_RETRIES)
        )
    }

    @Test
    fun `a request that may have been sent is never made again`() {
        // Anything but "not sent" may have submitted the request: a second one would be
        // refused as a duplicate at best.
        val mayBeSent = listOf(
            DashSdkError.NetworkError("dapi unreachable"),
            DashSdkError.Timeout("no answer"),
            RuntimeException("unknown"),
            IllegalStateException("contact request not sent: looks like it, is not it")
        )
        for (failure in mayBeSent) {
            assertFalse("$failure", SendContactRequestWorker.retriesFailedSend(failure, 0))
        }
    }

    @Test
    fun `the retries start at the shortest backoff, what they wait for takes seconds`() {
        assertEquals(10L, SendContactRequestOperation.NOT_SENT_RETRY_BACKOFF_SECONDS)
    }
}
