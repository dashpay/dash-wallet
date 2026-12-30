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

import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.database.entity.DashPayContactRequest
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.OwnProfileRead
import de.schildbach.wallet.service.platform.sdk.ResolvedUsername
import de.schildbach.wallet.service.platform.sdk.SdkProfileMapping
import de.schildbach.wallet.ui.payments.send.localContactOf
import de.schildbach.wallet_test.R
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient
import org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange
import org.dashfoundation.dashsdk.wallet.ShieldedTipReview
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactPayChoiceTest {
    private val contactId = Identifier.from(ByteArray(32) { 2 }).toString()
    private val contract = SdkProfileMapping.minimalDashPayContract(Identifier.from(ByteArray(32) { 9 }))

    private fun profile(address: ByteArray?): OwnProfileRead? {
        val field = address?.let { ""","shieldedAddress":"${java.util.Base64.getEncoder().encodeToString(it)}"""" } ?: ""
        val json = """[{"${'$'}id":"$contactId","${'$'}ownerId":"$contactId","${'$'}revision":1,"displayName":"Bob"$field}]"""
        return SdkProfileMapping.ownProfileFromJson(json, Identifier.from(contactId), contract)
    }

    private fun review(unresolved: Boolean) = ContactTipReview(
        "ab".repeat(32),
        ShieldedTipReview(
            recipient = ShieldedTipRecipient(ByteArray(32) { 2 }, ByteArray(43) { 4 }),
            change = ShieldedTipRecipientChange.New,
            unresolved = unresolved
        ),
        ShieldedPaySource.SHIELDED
    )

    private val notPublished = ShieldedAvailability.Unavailable(ShieldedUnavailableReason.NOT_PUBLISHED)

    @Test
    fun theChoiceOpens_onlyWithPlatformAndTheShieldedRuntimeOn() {
        assertTrue(contactPayChoiceEnabled(supportsPlatform = true, shieldedFlag = true))
        assertFalse(contactPayChoiceEnabled(supportsPlatform = true, shieldedFlag = false))
        assertFalse("an unreadable flag pays on Core, as before", contactPayChoiceEnabled(true, null))
        assertFalse(contactPayChoiceEnabled(supportsPlatform = false, shieldedFlag = true))
    }

    @Test
    fun precheck_noProfile_noAddress_orAnAddressOfAnotherSize_isNotPublished() {
        assertEquals(notPublished, shieldedPrecheck(null))
        assertEquals(notPublished, shieldedPrecheck(profile(null)))
        assertEquals(notPublished, shieldedPrecheck(profile(ByteArray(42) { 1 })))
        assertNull("a 43-byte address goes to the review", shieldedPrecheck(profile(ByteArray(43) { 1 })))
    }

    @Test
    fun review_payable_pending_orUnknown() {
        val payable = review(unresolved = false)
        assertEquals(ShieldedAvailability.Available(payable, contactId), shieldedAvailabilityOf(payable, contactId))
        assertEquals(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING),
            shieldedAvailabilityOf(review(unresolved = true), contactId)
        )
        assertEquals(
            "a runtime that is not ready is unknown, never not published",
            ShieldedAvailability.CouldNotCheck,
            shieldedAvailabilityOf(null, contactId)
        )
    }

    @Test
    fun refusals_theTypedOnesAreUnavailable_everythingElseCouldNotBeChecked() {
        assertEquals(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_MOVED),
            shieldedAvailabilityOf(DashSdkError.PlatformWallet.ShieldedTipRecipientMismatch("moved"))
        )
        assertEquals(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_NOT_FOUND),
            shieldedAvailabilityOf(DashSdkError.PlatformWallet.ShieldedTipNameNotFound("no such name"))
        )
        assertEquals(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.NOT_PUBLISHED),
            shieldedAvailabilityOf(DashSdkError.PlatformWallet.ShieldedTipNoShieldedAddress("no address"))
        )
        listOf(
            DashSdkError.PlatformWallet.WalletOperation("profile publishes no valid shielded address"),
            DashSdkError.PlatformWallet.ShieldedRecoveryCorrupted("corrupted"),
            DashSdkError.NetworkError("down"),
            IllegalStateException("proof")
        ).forEach { error ->
            assertEquals(error.javaClass.simpleName, ShieldedAvailability.CouldNotCheck, shieldedAvailabilityOf(error))
        }
    }

    @Test
    fun core_whenTheWalletHoldsTheirRequest_asTheCorePaymentDecides() {
        val profile = DashPayProfile(contactId, "bob")
        val theirs = mockk<DashPayContactRequest>(relaxed = true)
        val ours = mockk<DashPayContactRequest>(relaxed = true)
        assertEquals(
            CoreAvailability.Available,
            coreAvailabilityOf(UsernameSearchResult("bob", profile, ours, theirs))
        )
        assertEquals(
            "an incoming request alone carries their payment keys: Core can pay them",
            CoreAvailability.Available,
            coreAvailabilityOf(UsernameSearchResult("bob", profile, null, theirs))
        )
        assertEquals(
            "only our request to them: nothing to pay them at",
            CoreAvailability.NotOffered,
            coreAvailabilityOf(UsernameSearchResult("bob", profile, ours, null))
        )
        assertEquals(CoreAvailability.NotOffered, coreAvailabilityOf(UsernameSearchResult("bob", profile, null, null)))
        assertEquals(CoreAvailability.NotOffered, coreAvailabilityOf(null))
    }

    @Test
    fun opening_aSecondTapWhileTheFirstIsDeciding_isRefused_untilReleased() {
        val opening = ContactPayChoiceOpening()
        assertTrue(opening.tryClaim())
        assertFalse("the second tap queues no second sheet", opening.tryClaim())
        opening.release()
        assertTrue(opening.tryClaim())
    }

    @Test
    fun theReview_getsTheContactId_onlyForSomeoneWhoseRequestTheWalletHolds() {
        val profile = DashPayProfile(contactId, "bob")
        val theirs = mockk<DashPayContactRequest>(relaxed = true)
        assertEquals(contactId, reviewContactIdOf(contactId, UsernameSearchResult("bob", profile, null, theirs)))
        assertNull(reviewContactIdOf(contactId, UsernameSearchResult("bob", profile, theirs, null)))
        assertNull(reviewContactIdOf(contactId, null))
    }

    @Test
    fun aNonContactsName_notFound_movedElsewhere_orStillTheirs() {
        assertEquals(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_NOT_FOUND),
            nonContactNameCheck(null, contactId)
        )
        val other = Identifier.from(ByteArray(32) { 7 }).toString()
        assertEquals(ShieldedAvailability.CouldNotCheck, nonContactNameCheck(ResolvedUsername("bob", "bob", other), contactId))
        assertNull(nonContactNameCheck(ResolvedUsername("bob", "bob", contactId), contactId))
    }

    @Test
    fun aReview_mustNameTheResolvedIdentity() {
        assertTrue(reviewMatchesRecipient(review(unresolved = false), contactId))
        assertFalse(reviewMatchesRecipient(review(unresolved = false), Identifier.from(ByteArray(32) { 7 }).toString()))
        assertFalse("an undecodable id never matches", reviewMatchesRecipient(review(unresolved = false), "not base58!"))
    }

    private val ownId = Identifier.from(ByteArray(32) { 7 }).toString()

    private fun request(from: String, to: String) =
        DashPayContactRequest(from, to, 0, ByteArray(0), 0, 0, 1_000L, null, null)

    @Test
    fun theirRequestHeld_withoutACachedProfile_isAContact_andOffersCore() = runBlocking {
        val theirs = request(from = contactId, to = ownId)
        val contact = localContactOf(
            contactId,
            "bob",
            cached = { null },
            requestsFrom = { if (it == contactId) listOf(theirs) else emptyList() },
            requestsTo = { emptyList() }
        )

        assertEquals(CoreAvailability.Available, coreAvailabilityOf(contact))
        assertEquals(contactId, reviewContactIdOf(contactId, contact))
        assertEquals("bob", contact?.username)
        assertEquals(DashPayProfile(contactId, "bob"), contact?.dashPayProfile)
        assertEquals(theirs, contact?.fromContactRequest)
        assertNull(contact?.toContactRequest)
    }

    @Test
    fun anEstablishedContact_withoutACachedProfile_keepsBothRequests() = runBlocking {
        val theirs = request(from = contactId, to = ownId)
        val ours = request(from = ownId, to = contactId)
        val contact = localContactOf(
            contactId,
            "bob",
            cached = { null },
            requestsFrom = { if (it == contactId) listOf(theirs) else emptyList() },
            requestsTo = { if (it == contactId) listOf(ours) else emptyList() }
        )

        assertEquals(UsernameSearchResult.Type.CONTACT_ESTABLISHED, contact?.type)
        assertEquals(CoreAvailability.Available, coreAvailabilityOf(contact))
    }

    @Test
    fun noRequestFromThem_isNotAContact_withOrWithoutOursAndWithoutAProfile() = runBlocking {
        val ours = request(from = ownId, to = contactId)
        listOf(emptyList(), listOf(ours)).forEach { sent ->
            val contact = localContactOf(
                contactId,
                "bob",
                cached = { null },
                requestsFrom = { emptyList() },
                requestsTo = { sent }
            )
            assertNull(contact)
            assertEquals(CoreAvailability.NotOffered, coreAvailabilityOf(contact))
            assertNull(reviewContactIdOf(contactId, contact))
        }
    }

    @Test
    fun aCachedProfile_answersAsBefore_withoutReadingTheRequestsAgain() = runBlocking {
        val cachedContact = UsernameSearchResult(
            "Bob",
            DashPayProfile(contactId, "Bob", "Bob B."),
            null,
            request(from = contactId, to = ownId)
        )
        val contact = localContactOf(
            contactId,
            "bob",
            cached = { cachedContact },
            requestsFrom = { error("not read") },
            requestsTo = { error("not read") }
        )
        assertEquals(cachedContact, contact)

        val nonContact = UsernameSearchResult("Bob", DashPayProfile(contactId, "Bob"), null, null)
        val notOffered = localContactOf(
            contactId,
            "bob",
            cached = { nonContact },
            requestsFrom = { error("not read") },
            requestsTo = { error("not read") }
        )
        assertEquals(CoreAvailability.NotOffered, coreAvailabilityOf(notOffered))
    }

    @Test
    fun aFailedRequestRead_throws_soCoreCouldNotBeChecked() = runBlocking {
        val thrown = runCatching {
            localContactOf(
                contactId,
                "bob",
                cached = { null },
                requestsFrom = { throw IllegalStateException("db") },
                requestsTo = { emptyList() }
            )
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
    }

    /** Each text that names the recipient: the contact wording, and the one for anyone else. */
    private val wordings = listOf(
        Triple(
            ShieldedAvailability.Available(review(unresolved = false), contactId),
            R.string.contact_pay_choice_shielded_available,
            R.string.contact_pay_choice_username_shielded_available
        ),
        Triple(
            notPublished,
            R.string.contact_pay_choice_not_published,
            R.string.contact_pay_choice_username_not_published
        ),
        Triple(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.EARLIER_PAYMENT_PENDING),
            R.string.contact_pay_choice_payment_pending,
            R.string.contact_pay_choice_username_payment_pending
        ),
        Triple(
            ShieldedAvailability.Unavailable(ShieldedUnavailableReason.USERNAME_UNKNOWN),
            R.string.contact_pay_choice_username_unknown,
            R.string.contact_pay_choice_username_not_known
        )
    )

    @Test
    fun theShieldedText_saysContactOnlyForAContact_andUsernameForAnyoneElseOrWhileUnknown() {
        wordings.forEach { (shielded, contact, username) ->
            assertEquals(contact, shieldedStatusRes(shielded, CoreAvailability.Available))
            listOf(CoreAvailability.NotOffered, CoreAvailability.Checking, CoreAvailability.CouldNotCheck).forEach {
                assertEquals("$it", username, shieldedStatusRes(shielded, it))
            }
        }
    }

    @Test
    fun theShieldedRow_isStillChecking_untilTheContactReadAnswers() {
        wordings.forEach { (shielded, _, _) ->
            val state = ContactPayChoiceUIState(contactId, "bob", CoreAvailability.Checking, shielded)
            assertEquals(ShieldedAvailability.Checking, shownShielded(state))
            listOf(CoreAvailability.Available, CoreAvailability.NotOffered, CoreAvailability.CouldNotCheck).forEach {
                assertEquals("$it", shielded, shownShielded(state.copy(core = it)))
            }
        }
    }
}
