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

import de.schildbach.wallet.service.platform.sdk.PublishedVerificationLink
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What [BroadcastIdentityVerifyWorker] reports and records for each outcome of the one
 * verification-link write. The rule these pin: only an attempt that may have been submitted
 * is recorded as uncertain. An attempt that submitted nothing leaves the obligation pending.
 */
class VerifyPublicationOutcomeTest {

    private val link = PublishedVerificationLink("a11ce", "https://example.com/proof")

    @Test
    fun aBroadcast_isPublished_andNeitherAnErrorNorUncertain() {
        val outcome = verifyPublicationOutcome(SdkWriteResult.Broadcast(link))

        assertEquals(link, outcome.published)
        assertFalse(outcome.mayHaveBeenSubmitted)
        assertNull(outcome.errorMessage)
        assertNull(outcome.cause)
    }

    @Test
    fun nothingSubmitted_isAFailure_butNotUncertain() {
        val cause = IllegalStateException("SDK wallet not loaded")
        val outcome = verifyPublicationOutcome(
            SdkWriteResult.NotBroadcast("app wallet not bound to the SDK", cause)
        )

        assertNull(outcome.published)
        // Nothing left the wallet, so there is no publication to be uncertain about.
        assertFalse(outcome.mayHaveBeenSubmitted)
        assertEquals("nothing published: app wallet not bound to the SDK", outcome.errorMessage)
        assertSame(cause, outcome.cause)
    }

    @Test
    fun anAmbiguousAttempt_isUncertain_andNeverPublished() {
        val cause = RuntimeException("connection dropped mid-submit")
        val outcome = verifyPublicationOutcome(SdkWriteResult.Ambiguous(cause))

        assertNull(outcome.published)
        assertTrue(outcome.mayHaveBeenSubmitted)
        assertEquals("connection dropped mid-submit", outcome.errorMessage)
        assertSame(cause, outcome.cause)
    }

    @Test
    fun anAmbiguousAttemptWithoutAMessage_namesTheErrorType() {
        val outcome = verifyPublicationOutcome(SdkWriteResult.Ambiguous(IllegalStateException()))

        assertEquals("Unknown error - IllegalStateException", outcome.errorMessage)
    }

    @Test
    fun errorMessages_fitTheWorkOutputBudget() {
        val long = "x".repeat(20_000)

        val notSubmitted = verifyPublicationOutcome(SdkWriteResult.NotBroadcast(long))
        val ambiguous = verifyPublicationOutcome(SdkWriteResult.Ambiguous(RuntimeException(long)))

        assertEquals(VERIFY_ERROR_MESSAGE_MAX, notSubmitted.errorMessage?.length)
        assertEquals(VERIFY_ERROR_MESSAGE_MAX, ambiguous.errorMessage?.length)
    }
}
