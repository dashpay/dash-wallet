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

package de.schildbach.wallet.ui.payments.contact

import de.schildbach.wallet.database.dao.DashPayContactRequestDao
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The pay choice's tip review is contained: a blocking native call cannot hold the choice past its deadline. */
class ContactPayChoiceRepositoryTest {
    private val shielded = mockk<ShieldedBalanceService>()

    private fun repository(timeoutMs: Long) =
        ContactPayChoiceRepository(
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            shielded,
            timeoutMs
        )

    private val review = ContactTipReview(
        "ab".repeat(32),
        ShieldedTipReview(
            recipient = ShieldedTipRecipient(ByteArray(32) { 2 }, ByteArray(43) { 4 }),
            change = ShieldedTipRecipientChange.New,
            unresolved = false
        ),
        ShieldedPaySource.SHIELDED
    )

    @Test
    fun aReviewBlockedInANativeCall_isAbandonedAtTheDeadline_andItsLateAnswerDropped() = runBlocking {
        val release = CountDownLatch(1)
        // Blocks the thread as `bindShielded` / the native review do: no suspension point.
        coEvery { shielded.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", "contact") } answers {
            release.await(30, TimeUnit.SECONDS)
            review
        }
        try {
            val startedNs = System.nanoTime()
            val answer = repository(timeoutMs = 200).reviewShieldedTip("bob", "contact")
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000

            assertNull("no answer within the deadline is unknown", answer)
            assertTrue("returned after ${elapsedMs}ms, not when the native call ends", elapsedMs < 5_000)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun anAnswerInTime_andARefusal_passThrough() = runBlocking {
        coEvery { shielded.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", "contact") } returns review
        assertEquals(review, repository(timeoutMs = 5_000).reviewShieldedTip("bob", "contact"))

        coEvery { shielded.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", "contact") } returns null
        assertNull(repository(timeoutMs = 5_000).reviewShieldedTip("bob", "contact"))

        coEvery { shielded.reviewShieldedTip(ShieldedPaySource.SHIELDED, "bob", "contact") } throws
            DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch("moved")
        val thrown = runCatching { repository(timeoutMs = 5_000).reviewShieldedTip("bob", "contact") }.exceptionOrNull()
        assertTrue(thrown is DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch)
    }

    @Test
    fun localContact_readsTheHeldRequests_whenTheProfileIsNotCached() = runBlocking {
        val contactId = "contact"
        val platformRepo = mockk<PlatformRepo>()
        val requests = mockk<DashPayContactRequestDao>()
        val theirs = DashPayContactRequest(contactId, "me", 0, ByteArray(0), 0, 0, 1_000L, null, null)
        coEvery { platformRepo.getLocalUserDataByUserId(contactId) } returns null
        coEvery { requests.loadToOthers(contactId) } returns listOf(theirs)
        coEvery { requests.loadFromOthers(contactId) } returns emptyList()
        val repository = ContactPayChoiceRepository(
            platformRepo,
            requests,
            mockk(relaxed = true),
            mockk(relaxed = true),
            shielded,
            5_000
        )

        val contact = repository.localContact(contactId, "bob")
        assertEquals(CoreAvailability.Available, coreAvailabilityOf(contact))
        assertEquals("bob", contact?.dashPayProfile?.username)

        coEvery { requests.loadToOthers(contactId) } returns emptyList()
        assertEquals(CoreAvailability.NotOffered, coreAvailabilityOf(repository.localContact(contactId, "bob")))
    }
}
