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

package de.schildbach.wallet.ui.dashpay.widget

import de.schildbach.wallet.ui.ContactRelation.Relationship
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the profile sheet shows "Once <user> accepts your request you can pay directly to the username". */
class ContactRequestPaneDisclaimerTest {
    private val pending = listOf(Relationship.NONE, Relationship.INVITING, Relationship.INVITED)
    private val payable = listOf(Relationship.INVITE_RECEIVED, Relationship.ACCEPTING_INVITE, Relationship.FRIENDS)

    @Test
    fun aPendingRelationship_withoutShieldedPay_showsTheDisclaimer() {
        pending.forEach { assertTrue(it.name, showsPendingDisclaimer(it, canSendContactRequest = true, showShieldedPay = false)) }
    }

    @Test
    fun aShieldedPay_hidesTheDisclaimer_becauseTheUserCanAlreadyPay() {
        pending.forEach { assertFalse(it.name, showsPendingDisclaimer(it, canSendContactRequest = true, showShieldedPay = true)) }
    }

    @Test
    fun noContactRequestPossible_hidesTheDisclaimer() {
        pending.forEach {
            assertFalse(it.name, showsPendingDisclaimer(it, canSendContactRequest = false, showShieldedPay = false))
            assertFalse(it.name, showsPendingDisclaimer(it, canSendContactRequest = false, showShieldedPay = true))
        }
    }

    @Test
    fun aRelationshipThatAlreadyPays_neverShowsTheDisclaimer() {
        payable.forEach {
            assertFalse(it.name, showsPendingDisclaimer(it, canSendContactRequest = true, showShieldedPay = false))
            assertFalse(it.name, showsPendingDisclaimer(it, canSendContactRequest = true, showShieldedPay = true))
        }
    }
}
