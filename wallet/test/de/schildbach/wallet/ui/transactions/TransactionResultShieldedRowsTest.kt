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

package de.schildbach.wallet.ui.transactions

import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet.service.platform.sdk.PlatformActivityDetail
import de.schildbach.wallet_test.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The result screen's icon and the shielded-activity sheet's To side (MO-1248). */
class TransactionResultShieldedRowsTest {
    private val resolve: (Int) -> String = { "res:$it" }
    private val address = "tdash1qexampleshieldedaddress"

    private fun detail(
        toAddress: String? = address,
        toBalanceRes: Int? = null,
        ownAddress: String? = null,
        toRecipient: ShieldedTipRecipient? = null
    ) = PlatformActivityDetail(
        titleRes = R.string.transaction_details_amount_sent,
        iconType = TxDisplayCacheEntry.ICON_SENT,
        principalDuffs = 1_000L,
        outgoing = true,
        signless = false,
        feeDuffs = 10L,
        timestampMs = 5_000L,
        statusRes = R.string.transaction_details_status_confirmed,
        memo = null,
        routeRes = null,
        fromBalanceRes = R.string.external_send_balance_shielded,
        toBalanceRes = toBalanceRes,
        toAddress = toAddress,
        ownAddress = ownAddress,
        toRecipient = toRecipient
    )

    // ── Icon ─────────────────────────────────────────────────────────────

    @Test
    fun aShieldedPayment_showsTheShield_evenWhenItsHostAsksForTheCheckMark() {
        assertEquals(R.drawable.ic_shielded_balance, resultIconOverrideRes(false, true, R.drawable.check_animated))
        assertEquals(R.drawable.ic_shielded_balance, resultIconOverrideRes(false, true, null))
    }

    @Test
    fun aCoreSend_keepsItsHostsCheckMark_andAFailureItsIcon() {
        assertEquals(R.drawable.check_animated, resultIconOverrideRes(false, false, R.drawable.check_animated))
        assertNull(resultIconOverrideRes(false, false, null))
        assertEquals(R.drawable.ic_transaction_failed, resultIconOverrideRes(true, true, R.drawable.check_animated))
        assertEquals(R.drawable.ic_transaction_failed, resultIconOverrideRes(true, false, null))
    }

    // ── To side ──────────────────────────────────────────────────────────

    @Test
    fun aRecordedRecipient_isNamedInTo_andTheAddressKeepsItsOwnRow() {
        val bob = ShieldedTipRecipient("04".repeat(43), "BobId", "bob", "Bob B", 1L)
        val rows = platformToRowsOf(detail(toRecipient = bob), resolve)
        assertEquals(listOf("Bob B", "bob"), rows.toLines)
        assertNull(rows.copyableTo)
        assertEquals(listOf(address), rows.copyableAddresses)
    }

    @Test
    fun aRecipientWithNoDisplayName_orTheUsernameAgain_isNamedByUsernameOnly() {
        val bob = ShieldedTipRecipient("04".repeat(43), "BobId", "bob", null, 1L)
        assertEquals(listOf("bob"), platformToRowsOf(detail(toRecipient = bob), resolve).toLines)
        assertEquals(
            listOf("bob"),
            platformToRowsOf(detail(toRecipient = bob.copy(displayName = "@Bob")), resolve).toLines
        )
    }

    @Test
    fun noRecordedRecipient_keepsTheCopyableToAddress() {
        val rows = platformToRowsOf(detail(), resolve)
        assertEquals(emptyList<String>(), rows.toLines)
        assertEquals(address, rows.copyableTo)
        assertEquals(emptyList<String>(), rows.copyableAddresses)
    }

    @Test
    fun aBalanceDestination_isNamed_andAnOwnAddressKeepsItsRow() {
        val rows = platformToRowsOf(
            detail(toAddress = null, toBalanceRes = R.string.external_send_balance_shielded, ownAddress = "own"),
            resolve
        )
        assertEquals(listOf("res:${R.string.external_send_balance_shielded}"), rows.toLines)
        assertNull(rows.copyableTo)
        assertEquals(listOf("own"), rows.copyableAddresses)
    }
}
