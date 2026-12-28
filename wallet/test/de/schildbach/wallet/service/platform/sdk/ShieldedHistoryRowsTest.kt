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

package de.schildbach.wallet.service.platform.sdk

import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet_test.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ShieldedHistoryRowsTest {
    @Before
    fun setUp() {
        useSdkWithdrawalCoreFeeRate()
    }


    private val resolve: (Int) -> String = { "res:$it" }

    private val entryHex = "ab".repeat(32)

    // The pre-ownership cases: every counterparty is the wallet's own.
    private fun planRow(e: ShieldedActivityEntry, r: (Int) -> String, own: CounterpartyOwnership = CounterpartyOwnership.OWN) =
        (planShieldedHistoryRowOrSkip(e, own, r) as? ShieldedRowPlan.Row)?.entry

    private fun planOrSkip(e: ShieldedActivityEntry, r: (Int) -> String, own: CounterpartyOwnership = CounterpartyOwnership.OWN) =
        planShieldedHistoryRowOrSkip(e, own, r)

    // Withdrawals: already paid on Core (the L1 row renders them).
    private fun planRows(entries: List<ShieldedActivityEntry>, r: (Int) -> String) = planShieldedHistoryRows(
        entries,
        {
            if (it.kindTag == ShieldedActivityKindTag.WITHDRAWAL) CounterpartyOwnership.OWN_PAID_ON_CORE else CounterpartyOwnership.OWN
        },
        r
    )

    private fun detailOf(e: ShieldedActivityEntry, own: CounterpartyOwnership = CounterpartyOwnership.OWN) =
        platformActivityDetailOf(e, own)

    private fun entry(
        kindTag: Int,
        amountCredits: Long = 5_000_000L,
        feeCredits: Long? = 1_000_000L,
        status: ShieldedActivityStatus = ShieldedActivityStatus.CONFIRMED,
        id: String = entryHex,
        accountIndex: Int = 0,
        memo: String? = null,
        timestampMs: Long = 1_700_000_000_000L,
        counterparty: ByteArray = ByteArray(0),
        identityId: ByteArray = ByteArray(0),
        direction: ShieldedActivityDirection = ShieldedActivityDirection.OUT,
        noteCmxs: ByteArray = ByteArray(0)
    ) = ShieldedActivityEntry(
        id = id,
        direction = direction,
        timestampMs = timestampMs,
        memo = memo,
        kindTag = kindTag,
        accountIndex = accountIndex,
        amountCredits = amountCredits,
        feeCredits = feeCredits,
        status = status,
        counterparty = counterparty,
        identityId = identityId,
        noteCmxs = noteCmxs
    )

    // ── The QA case (D-19T1-05) ────────────────────────────────────────

    @Test
    fun identityCreate_qaCase_isIdentityRegistrationOfThePrincipalOnly() {
        val row = planRow(
            entry(ShieldedActivityKindTag.IDENTITY_CREATE, amountCredits = 2_796_148_800L, feeCredits = 203_851_200L),
            resolve
        )
        assertNotNull(row)
        row!!
        // Principal only (dashwallet-ios parity): the fee is shown in the detail sheet.
        assertEquals(-2_796_148L, row.valueSatoshis)
        assertEquals(resolve(R.string.transaction_row_identity_registration), row.title)
        assertEquals(resolve(R.string.transaction_route_shielded), row.routeLabel)
        assertFalse(row.signless)
        assertEquals(TxDisplayCacheEntry.ICON_SENT, row.iconType)
        assertEquals(TxDisplayCacheEntry.BG_SENT, row.iconBgType)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_SENT, row.filterFlags)
        assertEquals(TxDisplayCacheEntry.SOURCE_SHIELDED, row.source)
        assertEquals("shielded:0:$entryHex", row.rowId)
        assertEquals(1, row.transactionAmount)
        assertEquals(1_700_000_000_000L, row.time)
        assertEquals("", row.statusText)
        assertFalse(row.hasErrors)
        assertNull(row.service)
        assertNull(row.exchangeRateFiatCode)
        assertNull(row.exchangeRateFiatValue)
        assertNull(row.contactUserId)
    }

    // ── Every kind tag ─────────────────────────────────────────────────

    private data class Expect(
        val title: Int,
        val icon: Int,
        val bg: Int,
        val sign: Int,
        val flag: Int,
        val route: Int,
        val signless: Boolean
    )

    @Test
    fun everySurfacedKind_mapsTitleIconSignFlagRouteAndSignless() {
        val expected = mapOf(
            ShieldedActivityKindTag.SHIELD to Expect(
                R.string.transaction_row_shielded, TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT,
                +1, TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, R.string.transaction_route_platform_to_shielded, true
            ),
            ShieldedActivityKindTag.RECEIVED to Expect(
                R.string.transaction_row_status_received, TxDisplayCacheEntry.ICON_RECEIVED,
                TxDisplayCacheEntry.BG_RECEIVED, +1, TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED,
                R.string.transaction_route_shielded, false
            ),
            ShieldedActivityKindTag.SENT to Expect(
                R.string.transaction_row_status_sent, TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT,
                -1, TxDisplayCacheEntry.FLAG_SHIELDED_SENT, R.string.transaction_route_shielded, false
            ),
            ShieldedActivityKindTag.UNSHIELD to Expect(
                R.string.transaction_row_unshielded, TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT,
                -1, TxDisplayCacheEntry.FLAG_SHIELDED_SENT, R.string.transaction_route_shielded_to_platform, true
            ),
            ShieldedActivityKindTag.WITHDRAWAL to Expect(
                R.string.transaction_row_internal_transfer, TxDisplayCacheEntry.ICON_INTERNAL,
                TxDisplayCacheEntry.BG_SENT, -1, TxDisplayCacheEntry.FLAG_SHIELDED_SENT,
                R.string.transaction_route_shielded_to_transparent, true
            ),
            ShieldedActivityKindTag.IDENTITY_CREATE to Expect(
                R.string.transaction_row_identity_registration, TxDisplayCacheEntry.ICON_SENT,
                TxDisplayCacheEntry.BG_SENT, -1, TxDisplayCacheEntry.FLAG_SHIELDED_SENT, R.string.transaction_route_shielded, false
            ),
            ShieldedActivityKindTag.SHIELD_FROM_IDENTITY to Expect(
                R.string.transaction_row_shielded, TxDisplayCacheEntry.ICON_INTERNAL, TxDisplayCacheEntry.BG_SENT,
                +1, TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, R.string.transaction_route_identity_to_shielded, true
            ),
            ShieldedActivityKindTag.IDENTITY_TOP_UP to Expect(
                R.string.transaction_row_identity_top_up, TxDisplayCacheEntry.ICON_SENT, TxDisplayCacheEntry.BG_SENT,
                -1, TxDisplayCacheEntry.FLAG_SHIELDED_SENT, R.string.transaction_route_shielded, false
            )
        )
        for ((tag, e) in expected) {
            val row = planRow(entry(tag, amountCredits = 5_000_000L, feeCredits = 1_000_000L), resolve)
            assertNotNull("tag $tag", row)
            row!!
            assertEquals("tag $tag title", resolve(e.title), row.title)
            assertEquals("tag $tag icon", e.icon, row.iconType)
            assertEquals("tag $tag bg", e.bg, row.iconBgType)
            assertEquals("tag $tag flag", e.flag, row.filterFlags)
            assertEquals("tag $tag route", resolve(e.route), row.routeLabel)
            assertEquals("tag $tag signless", e.signless, row.signless)
            // ±principal, never the fee; an internal move keeps its sign in the value. A
            // withdrawal's principal is its recorded gross.
            assertEquals("tag $tag value", e.sign * 5_000L, row.valueSatoshis)
        }
    }

    @Test
    fun memo_winsTheRoutePill() {
        val row = planRow(entry(ShieldedActivityKindTag.SHIELD, memo = "rent"), resolve)!!
        assertEquals("rent", row.routeLabel)
        assertEquals("", row.comment)
        // A blank memo is no memo.
        assertEquals(
            resolve(R.string.transaction_route_platform_to_shielded),
            planRow(entry(ShieldedActivityKindTag.SHIELD, memo = "  "), resolve)!!.routeLabel
        )
    }

    @Test
    fun deDupAndNoHonestAmountKinds_produceNoRow() {
        // 1 and 5 are Core transactions, already rendered as L1 rows.
        assertNull(planRow(entry(ShieldedActivityKindTag.SHIELD_FROM_ASSET_LOCK), resolve))
        assertNull(planRow(entry(ShieldedActivityKindTag.WITHDRAWAL), resolve, CounterpartyOwnership.OWN_PAID_ON_CORE))
        // 7: a self-transfer (maybe change of an own spend), no honest amount.
        assertNull(
            planRow(entry(ShieldedActivityKindTag.SHIELDED_SPEND, direction = ShieldedActivityDirection.INTERNAL), resolve)
        )
        // Unknown future tags.
        assertNull(planRow(entry(10), resolve))
        assertNull(planRow(entry(-1), resolve))
        assertEquals(
            ShieldedRowPlan.Skipped(ShieldedRowSkip.KIND_NOT_SHOWN),
            planOrSkip(entry(ShieldedActivityKindTag.WITHDRAWAL), resolve, CounterpartyOwnership.OWN_PAID_ON_CORE)
        )
    }

    // ── Status ─────────────────────────────────────────────────────────

    @Test
    fun status_pendingFailedUnknown_confirmedHasNone() {
        val expected = mapOf(
            ShieldedActivityStatus.PENDING to R.string.transaction_row_status_pending,
            ShieldedActivityStatus.FAILED to R.string.transaction_row_status_failed,
            ShieldedActivityStatus.UNKNOWN to R.string.transaction_row_status_unknown
        )
        for ((status, res) in expected) {
            for (tag in listOf(ShieldedActivityKindTag.SENT, ShieldedActivityKindTag.IDENTITY_CREATE, ShieldedActivityKindTag.RECEIVED)) {
                val row = planRow(entry(tag, status = status), resolve)!!
                assertEquals("tag $tag $status", resolve(res), row.statusText)
                // The title never changes with the status ("Sent", not "Sending").
                assertEquals("tag $tag $status", planRow(entry(tag), resolve)!!.title, row.title)
                // A failed entry moved nothing: its amount is struck through.
                assertEquals("tag $tag $status", status == ShieldedActivityStatus.FAILED, row.hasErrors)
            }
        }
        val sent = planRow(entry(ShieldedActivityKindTag.SENT), resolve)!!
        assertEquals(resolve(R.string.transaction_row_status_sent), sent.title)
        assertEquals("", sent.statusText)
        assertFalse(sent.hasErrors)
    }

    @Test
    fun ownWithdrawalAwaitingItsCorePayout_isPendingEvenWhenConfirmed() {
        val confirmed = planRow(entry(ShieldedActivityKindTag.WITHDRAWAL), resolve, CounterpartyOwnership.OWN)!!
        assertEquals(resolve(R.string.transaction_row_status_pending), confirmed.statusText)
        // Failed / Unknown win over the payout wait.
        assertEquals(
            resolve(R.string.transaction_row_status_failed),
            planRow(entry(ShieldedActivityKindTag.WITHDRAWAL, status = ShieldedActivityStatus.FAILED), resolve)!!.statusText
        )
        assertEquals(
            resolve(R.string.transaction_row_status_unknown),
            planRow(entry(ShieldedActivityKindTag.WITHDRAWAL, status = ShieldedActivityStatus.UNKNOWN), resolve)!!.statusText
        )
        // An external withdrawal has no payout to wait for.
        assertEquals("", planRow(entry(ShieldedActivityKindTag.WITHDRAWAL), resolve, CounterpartyOwnership.EXTERNAL)!!.statusText)
    }

    // ── Money: flooring, principal only, fee-unknown entries ───────────

    @Test
    fun credits_floorToDuffs() {
        val received = planRow(
            entry(ShieldedActivityKindTag.RECEIVED, amountCredits = 1_999L, feeCredits = null),
            resolve
        )!!
        assertEquals(1L, received.valueSatoshis)
        val sent = planRow(
            entry(ShieldedActivityKindTag.SENT, amountCredits = 1_000L, feeCredits = 999L),
            resolve
        )!!
        assertEquals(-1L, sent.valueSatoshis)
    }

    @Test
    fun outgoingWithUnknownFee_isShownWithItsPrincipal() {
        for (tag in listOf(
            ShieldedActivityKindTag.SENT,
            ShieldedActivityKindTag.UNSHIELD,
            ShieldedActivityKindTag.IDENTITY_CREATE,
            ShieldedActivityKindTag.IDENTITY_TOP_UP
        )) {
            val row = planRow(entry(tag, feeCredits = null), resolve)
            assertNotNull("tag $tag", row)
            assertEquals("tag $tag", -5_000L, row!!.valueSatoshis)
            // No fee row in the detail.
            assertNull("tag $tag", detailOf(entry(tag, feeCredits = null))!!.feeDuffs)
        }
        for (tag in listOf(
            ShieldedActivityKindTag.SHIELD,
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityKindTag.SHIELD_FROM_IDENTITY
        )) {
            assertNotNull("tag $tag", planRow(entry(tag, feeCredits = null), resolve))
        }
        // A principal at the edge of the range does not overflow anything any more.
        assertEquals(
            -creditsToDash(Long.MAX_VALUE).duffs,
            planRow(entry(ShieldedActivityKindTag.SENT, amountCredits = Long.MAX_VALUE, feeCredits = 1L), resolve)!!.valueSatoshis
        )
    }

    @Test
    fun noRecordedPrincipal_isRebuiltFromTheLinkedNotes_orTheRowIsSkipped() {
        val recipientNote = ByteArray(32) { 7 }
        val changeNote = ByteArray(32) { 8 }
        val values = ShieldedNoteValues(
            own = mapOf("08".repeat(32) to 900_000L),
            outgoing = mapOf("07".repeat(32) to 4_000_000L)
        )
        val restoredSend = entry(
            ShieldedActivityKindTag.SENT,
            amountCredits = 0L,
            feeCredits = null,
            noteCmxs = recipientNote + changeNote
        )
        // An outgoing kind: what left the wallet (the outgoing note), never its change.
        val row = (
            planShieldedHistoryRowOrSkip(restoredSend, CounterpartyOwnership.EXTERNAL, resolve, noteValues = values)
                as ShieldedRowPlan.Row
            ).entry
        assertEquals(-4_000L, row.valueSatoshis)
        assertEquals(4_000L, platformActivityDetailOf(restoredSend, CounterpartyOwnership.EXTERNAL, noteValues = values)!!.principalDuffs)
        // Nothing rebuilds it: no row and no detail.
        assertEquals(
            ShieldedRowPlan.Skipped(ShieldedRowSkip.AMOUNT_UNKNOWN),
            planShieldedHistoryRowOrSkip(restoredSend, CounterpartyOwnership.EXTERNAL, resolve)
        )
        assertNull(platformActivityDetailOf(restoredSend, CounterpartyOwnership.EXTERNAL))
        // An incoming kind uses the wallet's own notes.
        val restoredReceive = entry(
            ShieldedActivityKindTag.RECEIVED, amountCredits = 0L, feeCredits = null, noteCmxs = changeNote,
            direction = ShieldedActivityDirection.IN
        )
        assertEquals(
            900L,
            (planShieldedHistoryRowOrSkip(restoredReceive, CounterpartyOwnership.UNKNOWN, resolve, noteValues = values) as ShieldedRowPlan.Row)
                .entry.valueSatoshis
        )
        // A recorded principal is never replaced by note values.
        assertEquals(5_000_000L, reconstructedPrincipalCredits(entry(ShieldedActivityKindTag.SENT, noteCmxs = recipientNote), true, values))
        // A malformed cmx list rebuilds nothing.
        assertNull(reconstructedPrincipalCredits(entry(ShieldedActivityKindTag.SENT, amountCredits = 0L, noteCmxs = recipientNote.copyOf(31)), true, values))
    }

    // ── Planning a snapshot / de-dup / ids ─────────────────────────────

    @Test
    fun planRows_countsSkipsAndNeverCollidesWithAnL1Txid() {
        val l1Txid = "cd".repeat(32)
        val plan = planRows(
            listOf(
                // Same 32-byte value as the L1 txid, by construction.
                entry(ShieldedActivityKindTag.IDENTITY_CREATE, id = l1Txid),
                entry(ShieldedActivityKindTag.SHIELD_FROM_ASSET_LOCK, id = "01".repeat(32)),
                entry(ShieldedActivityKindTag.WITHDRAWAL, id = "02".repeat(32)),
                entry(ShieldedActivityKindTag.SENT, id = "03".repeat(32), amountCredits = 0L, feeCredits = null),
                // Same entry id on another account: a distinct row.
                entry(ShieldedActivityKindTag.RECEIVED, id = l1Txid, accountIndex = 1)
            ),
            resolve
        )
        assertEquals(listOf("shielded:0:$l1Txid", "shielded:1:$l1Txid"), plan.rows.map { it.rowId })
        assertTrue(plan.rows.none { it.rowId == l1Txid })
        assertTrue(plan.rows.all { it.source == TxDisplayCacheEntry.SOURCE_SHIELDED })
        assertEquals(mapOf(ShieldedRowSkip.KIND_NOT_SHOWN to 2, ShieldedRowSkip.AMOUNT_UNKNOWN to 1), plan.skipped)
    }

    @Test
    fun rowIdPredicateAndParser() {
        val id = shieldedHistoryRowId(3, entryHex.uppercase())
        assertEquals("shielded:3:$entryHex", id)
        assertTrue(isShieldedActivityRowId(id))
        assertEquals(ShieldedActivityRowKey(3, entryHex), parseShieldedHistoryRowId(id))

        assertFalse(isShieldedActivityRowId(entryHex))
        assertFalse(isShieldedActivityRowId("coinjoin_2026-11-09"))
        assertFalse(isShieldedActivityRowId("crowdnode"))
        assertNull(parseShieldedHistoryRowId(entryHex))
        assertNull(parseShieldedHistoryRowId("shielded:"))
        assertNull(parseShieldedHistoryRowId("shielded:x:$entryHex"))
        assertNull(parseShieldedHistoryRowId("shielded:-1:$entryHex"))
        assertNull(parseShieldedHistoryRowId("shielded:0:${entryHex.dropLast(2)}"))
        assertNull(parseShieldedHistoryRowId("shielded:0:${entryHex.uppercase()}"))
        assertNull(parseShieldedHistoryRowId("shielded:0:$entryHex:extra"))
        assertNull(parseShieldedHistoryRowId("shielded:99999999999:$entryHex"))
    }

    // ── Detail mapping ─────────────────────────────────────────────────

    @Test
    fun detail_qaCase_showsPrincipalAndFeeSeparately_andTheIdentityId() {
        val identity = ByteArray(32) { (it + 3).toByte() }
        val detail = detailOf(
            entry(
                ShieldedActivityKindTag.IDENTITY_CREATE,
                amountCredits = 2_796_148_800L,
                feeCredits = 203_851_200L,
                memo = "hi",
                identityId = identity
            )
        )!!
        assertEquals(R.string.transaction_row_identity_registration, detail.titleRes)
        assertEquals(2_796_148L, detail.principalDuffs)
        assertEquals(203_851L, detail.feeDuffs)
        assertTrue(detail.outgoing)
        assertFalse(detail.signless)
        assertEquals(R.string.transaction_details_status_confirmed, detail.statusRes)
        assertEquals("hi", detail.memo)
        assertEquals("hi", platformActivityTypeText(detail, resolve))
        assertNull(detail.fromBalanceRes)
        assertNull(detail.toBalanceRes)
        assertEquals(org.bitcoinj.core.Base58.encode(identity), detail.identityId)
        // toString never carries amounts, the memo or the identity.
        assertFalse(detail.toString().contains("2796148"))
        assertFalse(detail.toString().contains("hi)"))
        assertFalse(detail.toString().contains(detail.identityId!!))
    }

    @Test
    fun detail_fromToPerKind_andNoDetailWhereNoRow() {
        val shielded = R.string.external_send_balance_name_shielded
        val platform = R.string.external_send_balance_name_platform
        val identity = R.string.external_send_balance_name_identity
        val expected = mapOf(
            ShieldedActivityKindTag.SHIELD to (platform to shielded),
            ShieldedActivityKindTag.RECEIVED to (null to null),
            // A Sent names no From: the SDK records Platform- and Identity-funded payments as one.
            ShieldedActivityKindTag.SENT to (null to null),
            ShieldedActivityKindTag.UNSHIELD to (shielded to platform),
            ShieldedActivityKindTag.IDENTITY_CREATE to (null to null),
            ShieldedActivityKindTag.SHIELD_FROM_IDENTITY to (identity to shielded),
            ShieldedActivityKindTag.IDENTITY_TOP_UP to (shielded to identity)
        )
        for ((tag, fromTo) in expected) {
            val detail = detailOf(entry(tag))!!
            assertEquals("tag $tag from", fromTo.first, detail.fromBalanceRes)
            assertEquals("tag $tag to", fromTo.second, detail.toBalanceRes)
        }
        assertNull(detailOf(entry(ShieldedActivityKindTag.SHIELD_FROM_ASSET_LOCK)))
        assertNull(detailOf(entry(ShieldedActivityKindTag.WITHDRAWAL), CounterpartyOwnership.OWN_PAID_ON_CORE))
        assertNull(detailOf(entry(ShieldedActivityKindTag.SHIELDED_SPEND, direction = ShieldedActivityDirection.INTERNAL)))
        assertEquals(
            R.string.transaction_row_status_unknown,
            detailOf(entry(ShieldedActivityKindTag.SENT, status = ShieldedActivityStatus.UNKNOWN))!!.statusRes
        )
        assertEquals(
            R.string.transaction_row_status_failed,
            detailOf(entry(ShieldedActivityKindTag.SENT, status = ShieldedActivityStatus.FAILED))!!.statusRes
        )
        assertNull(detailOf(entry(ShieldedActivityKindTag.RECEIVED, feeCredits = null))!!.feeDuffs)
        // A zero fee is no fee row.
        assertNull(detailOf(entry(ShieldedActivityKindTag.SENT, feeCredits = 0L))!!.feeDuffs)
        // The block height, when the SDK recorded one.
        assertEquals(1234L, detailOf(entry(ShieldedActivityKindTag.SENT).copy(blockHeight = 1234L))!!.blockHeight)
        assertNull(detailOf(entry(ShieldedActivityKindTag.SENT))!!.blockHeight)
    }

    @Test
    fun detail_addresses_toForACounterparty_addressForAnOwnDestination() {
        val address = "tdash1qexampleaddressvalue0123456789"
        val unshield = entry(ShieldedActivityKindTag.UNSHIELD)
        val own = platformActivityDetailOf(unshield, CounterpartyOwnership.OWN, address)!!
        assertEquals(address, own.ownAddress)
        assertNull(own.toAddress)
        assertTrue(own.signless)
        assertEquals(resolve(R.string.transaction_route_shielded_to_platform), platformActivityTypeText(own, resolve))
        val external = platformActivityDetailOf(unshield, CounterpartyOwnership.EXTERNAL, address)!!
        assertEquals(address, external.toAddress)
        assertNull(external.ownAddress)
        assertFalse(external.signless)
        // The external route is the shortened recipient, on the row and as the sheet's type.
        assertEquals(shortenForRow(address), platformActivityTypeText(external, resolve))
        val row = (
            planShieldedHistoryRowOrSkip(unshield, CounterpartyOwnership.EXTERNAL, resolve, destinationAddress = address)
                as ShieldedRowPlan.Row
            ).entry
        assertEquals("tdash1…456789", row.routeLabel)
        // Kinds with no addressable destination never carry one.
        val received = platformActivityDetailOf(entry(ShieldedActivityKindTag.RECEIVED), CounterpartyOwnership.UNKNOWN, address)!!
        assertNull(received.toAddress)
        assertNull(received.ownAddress)
    }

    @Test
    fun shortening_rowPillSixDetailEight() {
        val value = "abcdefghijklmnopqrstuvwxyz"
        assertEquals("abcdef…uvwxyz", shortenForRow(value))
        assertEquals("abcdefgh…stuvwxyz", shortenForDetail(value))
        // Too short to shorten: as is.
        assertEquals("abcdefghijklm", shortenForRow("abcdefghijklm"))
    }

    // ── Counterparty ownership (tags 4 / 5 / 9) ────────────────────────

    @Test
    fun ownershipMatrix_unshieldWithdrawalTopUp() {
        val sent = resolve(R.string.transaction_row_status_sent)
        data class Case(val tag: Int, val own: CounterpartyOwnership, val title: String?, val icon: Int?, val skip: ShieldedRowSkip?)
        val cases = listOf(
            Case(ShieldedActivityKindTag.UNSHIELD, CounterpartyOwnership.OWN, resolve(R.string.transaction_row_unshielded), TxDisplayCacheEntry.ICON_INTERNAL, null),
            Case(ShieldedActivityKindTag.UNSHIELD, CounterpartyOwnership.EXTERNAL, sent, TxDisplayCacheEntry.ICON_SENT, null),
            Case(ShieldedActivityKindTag.UNSHIELD, CounterpartyOwnership.UNKNOWN, sent, TxDisplayCacheEntry.ICON_SENT, null),
            // Own withdrawal still in Platform's queue: an internal transfer until the payout is on Core.
            Case(ShieldedActivityKindTag.WITHDRAWAL, CounterpartyOwnership.OWN, resolve(R.string.transaction_row_internal_transfer), TxDisplayCacheEntry.ICON_INTERNAL, null),
            Case(ShieldedActivityKindTag.WITHDRAWAL, CounterpartyOwnership.OWN_PAID_ON_CORE, null, null, ShieldedRowSkip.KIND_NOT_SHOWN),
            Case(ShieldedActivityKindTag.WITHDRAWAL, CounterpartyOwnership.EXTERNAL, sent, TxDisplayCacheEntry.ICON_SENT, null),
            Case(ShieldedActivityKindTag.WITHDRAWAL, CounterpartyOwnership.UNKNOWN, null, null, ShieldedRowSkip.OWNERSHIP_UNKNOWN),
            Case(ShieldedActivityKindTag.IDENTITY_TOP_UP, CounterpartyOwnership.OWN, resolve(R.string.transaction_row_identity_top_up), TxDisplayCacheEntry.ICON_SENT, null),
            Case(ShieldedActivityKindTag.IDENTITY_TOP_UP, CounterpartyOwnership.EXTERNAL, sent, TxDisplayCacheEntry.ICON_SENT, null),
            Case(ShieldedActivityKindTag.IDENTITY_TOP_UP, CounterpartyOwnership.UNKNOWN, sent, TxDisplayCacheEntry.ICON_SENT, null)
        )
        for (c in cases) {
            val label = "tag ${c.tag} ${c.own}"
            val plan = planOrSkip(entry(c.tag), resolve, c.own)
            val detail = detailOf(entry(c.tag), c.own)
            if (c.skip != null) {
                assertEquals(label, ShieldedRowPlan.Skipped(c.skip), plan)
                assertNull(label, detail)
                continue
            }
            val row = (plan as ShieldedRowPlan.Row).entry
            assertEquals(label, c.title, row.title)
            assertEquals(label, c.icon, row.iconType)
            assertEquals(label, TxDisplayCacheEntry.BG_SENT, row.iconBgType)
            assertEquals(label, TxDisplayCacheEntry.FLAG_SHIELDED_SENT, row.filterFlags)
            // −principal whoever the counterparty is (a withdrawal's recorded gross).
            assertEquals(label, -5_000L, row.valueSatoshis)
            // Own unshield / withdrawal moves are signless; a top-up and every send are signed.
            val ownMove = c.own == CounterpartyOwnership.OWN && c.tag != ShieldedActivityKindTag.IDENTITY_TOP_UP
            assertEquals(label, ownMove, row.signless)
            detail!!
            assertEquals(label, R.string.external_send_balance_name_shielded, detail.fromBalanceRes)
            val expectedTo = when {
                c.own != CounterpartyOwnership.OWN -> null
                c.tag == ShieldedActivityKindTag.UNSHIELD -> R.string.external_send_balance_name_platform
                c.tag == ShieldedActivityKindTag.WITHDRAWAL -> R.string.external_send_balance_name_core
                else -> R.string.external_send_balance_name_identity
            }
            assertEquals(label, expectedTo, detail.toBalanceRes)
            // A withdrawal's sheet names its recorded gross as the amount withdrawn.
            val expectedTitle = when {
                c.tag == ShieldedActivityKindTag.WITHDRAWAL -> R.string.transaction_details_amount_withdrawn
                c.title == sent -> R.string.transaction_details_amount_sent
                else -> null
            }
            if (expectedTitle != null) assertEquals(label, expectedTitle, detail.titleRes)
        }
        // A pending send to someone else reads "Sent" with a "Pending" status.
        val pending = planRow(
            entry(ShieldedActivityKindTag.WITHDRAWAL, status = ShieldedActivityStatus.PENDING),
            resolve,
            CounterpartyOwnership.EXTERNAL
        )!!
        assertEquals(sent, pending.title)
        assertEquals(resolve(R.string.transaction_row_status_pending), pending.statusText)
    }

    @Test
    fun ownershipDoesNotChangeTheOwnByConstructionKinds() {
        for (tag in listOf(
            ShieldedActivityKindTag.SHIELD,
            ShieldedActivityKindTag.IDENTITY_CREATE,
            ShieldedActivityKindTag.SHIELD_FROM_IDENTITY,
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityKindTag.SENT
        )) {
            val own = planRow(entry(tag), resolve, CounterpartyOwnership.OWN)
            for (other in listOf(CounterpartyOwnership.EXTERNAL, CounterpartyOwnership.UNKNOWN)) {
                assertEquals("tag $tag $other", own, planRow(entry(tag), resolve, other))
            }
        }
    }

    // ── Counterparty decoding ──────────────────────────────────────────

    private val testnet = org.bitcoinj.params.TestNet3Params.get()
    private val decode: (ByteArray) -> String? = { decodeCoreScriptAddress(it, testnet) }
    private val hash = ByteArray(20) { (it + 1).toByte() }

    @Test
    fun coreScript_decodesP2pkhAndP2shOnly() {
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val p2sh = byteArrayOf(0xa9.toByte(), 0x14) + hash + byteArrayOf(0x87.toByte())
        val p2pkhAddress = decode(p2pkh)!!
        val p2shAddress = decode(p2sh)!!
        // Round-trip through Base58Check: version byte + the script's hash160 (testnet 140 / 19).
        assertTrue(org.bitcoinj.core.Base58.decodeChecked(p2pkhAddress).contentEquals(byteArrayOf(140.toByte()) + hash))
        assertTrue(org.bitcoinj.core.Base58.decodeChecked(p2shAddress).contentEquals(byteArrayOf(19) + hash))
        assertTrue(p2pkhAddress.startsWith("y")) // testnet P2PKH
        // The same hash on the testnet params the app uses.
        assertEquals(org.bitcoinj.core.Address.fromPubKeyHash(testnet, hash).toString(), p2pkhAddress)

        assertNull(decode(p2pkh.copyOf(24)))
        assertNull(decode(byteArrayOf(0x6a, 0x01, 0x00))) // OP_RETURN
        val wrongOp = p2pkh.copyOf().also { it[23] = 0x87.toByte() }
        assertNull(decode(wrongOp))
        assertNull(decode(ByteArray(0)))
        // Non-minimal pushes of the hash are not the P2PKH / P2SH templates.
        val pushData1 = byteArrayOf(0x76, 0xa9.toByte(), 0x4c, 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        assertNull(decode(pushData1))
        assertNull(decode(byteArrayOf(0xa9.toByte(), 0x4c, 0x14) + hash + byteArrayOf(0x87.toByte())))
        // An unparseable script (push longer than the script) and a trailing byte.
        assertNull(decode(byteArrayOf(0x76, 0xa9.toByte(), 0x14) + ByteArray(5)))
        assertNull(decode(p2pkh + byteArrayOf(0x00)))
        assertNull(decode(p2sh + byteArrayOf(0x00)))
    }

    @Test
    fun platformAddress_decodesTheStorageEncodingOnly() {
        assertTrue(platformAddressHashOf(byteArrayOf(0x00) + hash)!!.contentEquals(hash))
        assertTrue(platformAddressHashOf(byteArrayOf(0x01) + hash)!!.contentEquals(hash))
        assertNull(platformAddressHashOf(byteArrayOf(0xb0.toByte()) + hash))
        assertNull(platformAddressHashOf(hash))
        assertNull(platformAddressHashOf(ByteArray(43)))
    }

    @Test
    fun counterpartyQuery_perKind() {
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        assertTrue(
            counterpartyQueryFor(entry(ShieldedActivityKindTag.WITHDRAWAL, counterparty = p2pkh), decode)
                is CounterpartyQuery.CoreAddress
        )
        assertEquals(
            CounterpartyQuery.Undecodable,
            counterpartyQueryFor(entry(ShieldedActivityKindTag.WITHDRAWAL, counterparty = ByteArray(43)), decode)
        )
        assertTrue(
            counterpartyQueryFor(entry(ShieldedActivityKindTag.UNSHIELD, counterparty = byteArrayOf(0) + hash), decode)
                is CounterpartyQuery.PlatformAddressHash
        )
        assertEquals(
            CounterpartyQuery.Undecodable,
            counterpartyQueryFor(entry(ShieldedActivityKindTag.UNSHIELD, counterparty = p2pkh), decode)
        )
        assertTrue(
            counterpartyQueryFor(entry(ShieldedActivityKindTag.IDENTITY_TOP_UP, identityId = ByteArray(32)), decode)
                is CounterpartyQuery.Identity
        )
        assertEquals(
            CounterpartyQuery.Undecodable,
            counterpartyQueryFor(entry(ShieldedActivityKindTag.IDENTITY_TOP_UP), decode)
        )
        for (tag in listOf(0, 1, 2, 3, 6, 8)) {
            assertEquals("tag $tag", CounterpartyQuery.NotNeeded, counterpartyQueryFor(entry(tag, counterparty = p2pkh), decode))
        }
        // 7 ShieldedSpend: looked up by its counterparty's shape, like the kind it reads as.
        val spend = ShieldedActivityKindTag.SHIELDED_SPEND
        assertTrue(counterpartyQueryFor(entry(spend, counterparty = p2pkh), decode) is CounterpartyQuery.CoreAddress)
        assertTrue(
            counterpartyQueryFor(entry(spend, counterparty = byteArrayOf(1) + hash), decode)
                is CounterpartyQuery.PlatformAddressHash
        )
        assertTrue(counterpartyQueryFor(entry(spend, identityId = ByteArray(32)), decode) is CounterpartyQuery.Identity)
        assertEquals(CounterpartyQuery.Undecodable, counterpartyQueryFor(entry(spend, counterparty = ByteArray(5)), decode))
        assertEquals(CounterpartyQuery.NotNeeded, counterpartyQueryFor(entry(spend), decode))
        assertEquals(CounterpartyQuery.NotNeeded, counterpartyQueryFor(entry(spend, counterparty = ByteArray(43)), decode))
        assertEquals(
            CounterpartyQuery.NotNeeded,
            counterpartyQueryFor(
                entry(spend, counterparty = p2pkh, direction = ShieldedActivityDirection.INTERNAL),
                decode
            )
        )
        // Address-bearing queries never print the address.
        assertFalse(
            counterpartyQueryFor(entry(ShieldedActivityKindTag.WITHDRAWAL, counterparty = p2pkh), decode)
                .toString().contains(decode(p2pkh)!!)
        )
    }

    // ── 7 ShieldedSpend: re-read by its counterparty ───────────────────

    @Test
    fun shieldedSpend_readsAsTheKindItsCounterpartyNames() {
        val spend = ShieldedActivityKindTag.SHIELDED_SPEND
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val platform = byteArrayOf(0) + hash
        val identity = ByteArray(32) { 5 }
        val sent = resolve(R.string.transaction_row_status_sent)
        val unshielded = resolve(R.string.transaction_row_unshielded)

        // Platform address → Unshield.
        assertEquals(unshielded, planRow(entry(spend, counterparty = platform), resolve, CounterpartyOwnership.OWN)!!.title)
        assertEquals(sent, planRow(entry(spend, counterparty = platform), resolve, CounterpartyOwnership.EXTERNAL)!!.title)
        // Core script → Withdrawal, with the withdrawal's ownership rules.
        assertEquals(
            resolve(R.string.transaction_row_internal_transfer),
            planRow(entry(spend, counterparty = p2pkh), resolve, CounterpartyOwnership.OWN)!!.title
        )
        assertEquals(sent, planRow(entry(spend, counterparty = p2pkh), resolve, CounterpartyOwnership.EXTERNAL)!!.title)
        assertEquals(
            ShieldedRowPlan.Skipped(ShieldedRowSkip.KIND_NOT_SHOWN),
            planOrSkip(entry(spend, counterparty = p2pkh), resolve, CounterpartyOwnership.OWN_PAID_ON_CORE)
        )
        assertEquals(
            ShieldedRowPlan.Skipped(ShieldedRowSkip.OWNERSHIP_UNKNOWN),
            planOrSkip(entry(spend, counterparty = p2pkh), resolve, CounterpartyOwnership.UNKNOWN)
        )
        // Identity → the registration look when own, otherwise a send.
        val ownIdentity = planRow(entry(spend, identityId = identity), resolve, CounterpartyOwnership.OWN)!!
        assertEquals(resolve(R.string.transaction_row_identity_registration), ownIdentity.title)
        assertEquals(sent, planRow(entry(spend, identityId = identity), resolve, CounterpartyOwnership.EXTERNAL)!!.title)
        // Orchard address → an unresolved "Shielded Spend", signed.
        val orchard = planRow(entry(spend, counterparty = ByteArray(43)), resolve, CounterpartyOwnership.UNKNOWN)!!
        assertEquals(resolve(R.string.transaction_row_shielded_spend), orchard.title)
        assertEquals(resolve(R.string.transaction_route_shielded), orchard.routeLabel)
        assertFalse(orchard.signless)
        // Every reclassified row is −principal, also with no recorded fee (every
        // restored spend); every detail carries the restore note.
        for (e in listOf(
            entry(spend, counterparty = platform),
            entry(spend, identityId = identity),
            entry(spend, counterparty = platform, feeCredits = null),
            entry(spend, counterparty = p2pkh, feeCredits = null),
            entry(spend, identityId = identity, feeCredits = null),
            entry(spend, counterparty = ByteArray(43), feeCredits = null)
        )) {
            assertEquals(-5_000L, planRow(e, resolve, CounterpartyOwnership.OWN)!!.valueSatoshis)
            assertTrue(detailOf(e)!!.restoredSpend)
        }
        assertFalse(detailOf(entry(ShieldedActivityKindTag.SENT))!!.restoredSpend)
        // A self-transfer (maybe change of an own spend) stays unshown.
        for (e in listOf(
            entry(spend, direction = ShieldedActivityDirection.INTERNAL),
            entry(spend, counterparty = platform, direction = ShieldedActivityDirection.INTERNAL),
            entry(spend, identityId = identity, direction = ShieldedActivityDirection.IN)
        )) {
            assertEquals(ShieldedRowPlan.Skipped(ShieldedRowSkip.KIND_NOT_SHOWN), planOrSkip(e, resolve, CounterpartyOwnership.OWN))
            assertNull(detailOf(e))
        }
        // An outgoing one with no target and nothing left the pool: no principal.
        assertEquals(
            ShieldedRowPlan.Skipped(ShieldedRowSkip.AMOUNT_UNKNOWN),
            planOrSkip(entry(spend, amountCredits = 0L), resolve, CounterpartyOwnership.OWN)
        )
    }

    @Test
    fun shieldedSpendTarget_byShape() {
        val spend = ShieldedActivityKindTag.SHIELDED_SPEND
        assertEquals(ShieldedSpendTarget.PLATFORM_ADDRESS, shieldedSpendTargetOf(entry(spend, counterparty = byteArrayOf(0) + hash)))
        assertEquals(ShieldedSpendTarget.CORE_SCRIPT, shieldedSpendTargetOf(entry(spend, counterparty = ByteArray(23))))
        assertEquals(ShieldedSpendTarget.SHIELDED_ADDRESS, shieldedSpendTargetOf(entry(spend, counterparty = ByteArray(43))))
        // A counterparty wins over an identity id; an identity needs exactly 32 bytes.
        assertEquals(
            ShieldedSpendTarget.CORE_SCRIPT,
            shieldedSpendTargetOf(entry(spend, counterparty = ByteArray(25), identityId = ByteArray(32)))
        )
        assertEquals(ShieldedSpendTarget.IDENTITY, shieldedSpendTargetOf(entry(spend, identityId = ByteArray(32))))
        // Outgoing with neither: the restore's rho-linked spend, unresolved.
        assertEquals(ShieldedSpendTarget.UNRESOLVED, shieldedSpendTargetOf(entry(spend, identityId = ByteArray(31))))
        assertEquals(ShieldedSpendTarget.UNRESOLVED, shieldedSpendTargetOf(entry(spend)))
        assertEquals(
            ShieldedSpendTarget.NONE,
            shieldedSpendTargetOf(entry(spend, direction = ShieldedActivityDirection.INTERNAL))
        )
        // Only kind 7 has a target.
        assertEquals(
            ShieldedSpendTarget.NONE,
            shieldedSpendTargetOf(entry(ShieldedActivityKindTag.SENT, counterparty = byteArrayOf(0) + hash))
        )
    }

    // ── Display addresses ──────────────────────────────────────────────

    @Test
    fun counterpartyDisplayAddress_perShape() {
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        // Core script → Base58 on the network.
        assertEquals(decode(p2pkh), counterpartyDisplayAddress(entry(ShieldedActivityKindTag.WITHDRAWAL, counterparty = p2pkh), testnet))
        // Platform address → bech32m (0xb0 P2PKH / 0x80 P2SH), decodable by the send-side parser.
        val platformP2pkh = counterpartyDisplayAddress(entry(ShieldedActivityKindTag.UNSHIELD, counterparty = byteArrayOf(0) + hash), testnet)!!
        assertTrue(platformP2pkh.startsWith("tdash1"))
        val decoded = decodePlatformAddress(platformP2pkh, org.dash.wallet.common.payments.parsers.AddressNetwork.DASH_TESTNET)!!
        assertEquals(0, decoded.addressType)
        assertTrue(decoded.hash.contentEquals(hash))
        val platformP2sh = counterpartyDisplayAddress(entry(ShieldedActivityKindTag.UNSHIELD, counterparty = byteArrayOf(1) + hash), testnet)!!
        assertEquals(1, decodePlatformAddress(platformP2sh, org.dash.wallet.common.payments.parsers.AddressNetwork.DASH_TESTNET)!!.addressType)
        // Orchard → bech32m with the 0x10 type byte (DIP-0018), round-tripping.
        val raw43 = ByteArray(43) { (it * 3).toByte() }
        val orchard = counterpartyDisplayAddress(entry(ShieldedActivityKindTag.SENT, counterparty = raw43), testnet)!!
        assertTrue(decodeOrchardAddress(orchard, "tdash")!!.contentEquals(raw43))
        // Mainnet HRP.
        assertTrue(
            counterpartyDisplayAddress(entry(ShieldedActivityKindTag.SENT, counterparty = raw43), org.bitcoinj.params.MainNetParams.get())!!
                .startsWith("dash1")
        )
        // None / undecodable.
        assertNull(counterpartyDisplayAddress(entry(ShieldedActivityKindTag.SENT), testnet))
        assertNull(counterpartyDisplayAddress(entry(ShieldedActivityKindTag.WITHDRAWAL, counterparty = ByteArray(5)), testnet))
    }

    // ── Restored own shields (Core → Shielded) ─────────────────────────

    /** A Received linking one note whose cmx is 32 × [idByte] (or [noteCmxs] when given). */
    private fun received(
        idByte: Int,
        amountCredits: Long,
        accountIndex: Int = 0,
        noteCmxs: ByteArray = ByteArray(32) { idByte.toByte() }
    ) = entry(
        ShieldedActivityKindTag.RECEIVED,
        amountCredits = amountCredits,
        feeCredits = null,
        id = "%02x".format(idByte).repeat(32),
        accountIndex = accountIndex,
        timestampMs = 0L,
        direction = ShieldedActivityDirection.IN,
        noteCmxs = noteCmxs
    )

    /** The OVK-recovered outgoing cmx set holding every note of [entries]. */
    private fun ovkRecovered(vararg entries: ShieldedActivityEntry): Set<String> =
        entries.flatMap { e ->
            (0 until e.noteCmxs.size / 32).map { i -> wireHexOf(e.noteCmxs.copyOfRange(i * 32, (i + 1) * 32)) }
        }.toSet()

    @Test
    fun ownShieldDuplicates_matchOnlyTheExactNoteValue_oneEntryPerLock() {
        val note = 49_980_000L
        val a = received(1, note)
        val b = received(2, note)
        val other = received(3, note + 1_000L)
        val off = received(4, note - 1)
        val ovk = ovkRecovered(a, b, other, off)
        // One lock: one of the two equal receives (row-id order), never the other amount.
        assertEquals(setOf(shieldedHistoryRowId(0, a.id)), ownShieldReceivedDuplicates(listOf(b, other, a), listOf(note), ovk))
        // Two locks of that value: both.
        assertEquals(
            setOf(shieldedHistoryRowId(0, a.id), shieldedHistoryRowId(0, b.id)),
            ownShieldReceivedDuplicates(listOf(a, b, other), listOf(note, note), ovk)
        )
        // A credit off by one is a different amount.
        assertEquals(emptySet<String>(), ownShieldReceivedDuplicates(listOf(off), listOf(note), ovk))
        // No locks: nothing.
        assertEquals(emptySet<String>(), ownShieldReceivedDuplicates(listOf(a), emptyList(), ovk))
        // Only Received entries are ever matched.
        val shield = entry(ShieldedActivityKindTag.SHIELD, amountCredits = note, noteCmxs = ByteArray(32) { 1 })
        assertEquals(emptySet<String>(), ownShieldReceivedDuplicates(listOf(shield), listOf(note), ovk))
    }

    @Test
    fun ownShieldDuplicates_aLiveShieldEntryConsumesItsLockFirst() {
        val note = 49_980_000L
        val live = entry(ShieldedActivityKindTag.SHIELD_FROM_ASSET_LOCK, amountCredits = note, id = "0a".repeat(32))
        val restored = received(1, note)
        val ovk = ovkRecovered(restored)
        // The lock is this live shield's: a receive of the same amount is not its duplicate.
        assertEquals(emptySet<String>(), ownShieldReceivedDuplicates(listOf(live, restored), listOf(note), ovk))
        assertEquals(
            setOf(shieldedHistoryRowId(0, restored.id)),
            ownShieldReceivedDuplicates(listOf(live, restored), listOf(note, note), ovk)
        )
    }

    @Test
    fun ownShieldDuplicates_aReceiveWithNoOvkRecordIsKept() {
        // A third-party payment of exactly the lock's note value: no outgoing record, never hidden.
        val note = 49_980_000L
        val thirdParty = received(1, note)
        val ownShield = received(2, note)
        assertEquals(emptySet<String>(), ownShieldReceivedDuplicates(listOf(thirdParty), listOf(note), emptySet()))
        assertEquals(
            emptySet<String>(),
            ownShieldReceivedDuplicates(listOf(thirdParty), listOf(note), ovkRecovered(ownShield))
        )
        // The own shield (a higher row id) takes the lock; the earlier third-party one is kept.
        assertEquals(
            setOf(shieldedHistoryRowId(0, ownShield.id)),
            ownShieldReceivedDuplicates(listOf(thirdParty, ownShield), listOf(note), ovkRecovered(ownShield))
        )
    }

    @Test
    fun ownShieldDuplicates_aReceiveWithOvkRecordsForAllItsNotesIsHidden() {
        val note = 49_980_000L
        val cmxA = ByteArray(32) { 0x11 }
        val cmxB = ByteArray(32) { 0x22 }
        val restored = received(1, note, noteCmxs = cmxA + cmxB)
        assertEquals(
            setOf(shieldedHistoryRowId(0, restored.id)),
            ownShieldReceivedDuplicates(listOf(restored), listOf(note), ovkRecovered(restored))
        )
    }

    @Test
    fun ownShieldDuplicates_partialOvkRecordsOrNoNotesAreKept() {
        val note = 49_980_000L
        val cmxA = ByteArray(32) { 0x11 }
        val cmxB = ByteArray(32) { 0x22 }
        val partial = received(1, note, noteCmxs = cmxA + cmxB)
        assertEquals(
            emptySet<String>(),
            ownShieldReceivedDuplicates(listOf(partial), listOf(note), setOf(wireHexOf(cmxA)))
        )
        // No linked notes: nothing proves the wallet built it.
        val noNotes = received(2, note, noteCmxs = ByteArray(0))
        assertEquals(
            emptySet<String>(),
            ownShieldReceivedDuplicates(listOf(noNotes), listOf(note), setOf(wireHexOf(cmxA)))
        )
        // A malformed cmx list is never a match.
        val malformed = received(3, note, noteCmxs = cmxA + ByteArray(5))
        assertEquals(
            emptySet<String>(),
            ownShieldReceivedDuplicates(listOf(malformed), listOf(note), setOf(wireHexOf(cmxA)))
        )
    }

    @Test
    fun planRows_dropsOwnShieldDuplicates_andCountsThem() {
        val duplicate = received(1, 49_980_000L)
        val genuine = received(2, 12_000L)
        val plan = planShieldedHistoryRows(
            listOf(duplicate, genuine),
            { CounterpartyOwnership.UNKNOWN },
            resolve,
            ownShieldReceivedDuplicates(listOf(duplicate, genuine), listOf(49_980_000L), ovkRecovered(duplicate))
        )
        assertEquals(listOf(shieldedHistoryRowId(0, genuine.id)), plan.rows.map { it.rowId })
        assertEquals(12L, plan.rows.single().valueSatoshis)
        assertEquals(mapOf(ShieldedRowSkip.OWN_SHIELD_DUPLICATE to 1), plan.skipped)
    }

    @Test
    fun shieldLockNoteCredits_isLockCreditsMinusThePoolFee() {
        // 100_000 duffs → 100_000_000 credits − (20_000 + 50_000_000).
        assertEquals(listOf(49_980_000L), shieldLockNoteCredits(listOf(100_000L), 20_000L))
        // At or below the fee, non-positive, or overflowing: no note value.
        assertEquals(emptyList<Long>(), shieldLockNoteCredits(listOf(50_020L, 50_000L, 0L, -5L, Long.MAX_VALUE), 20_000L))
        assertEquals(listOf(1_000L), shieldLockNoteCredits(listOf(50_021L), 20_000L))
        assertEquals(emptyList<Long>(), shieldLockNoteCredits(listOf(100_000L), -1L))
        assertEquals(emptyList<Long>(), shieldLockNoteCredits(listOf(100_000L), Long.MAX_VALUE))
    }

    // ── Unknown dates ──────────────────────────────────────────────────

    @Test
    fun undatedEntry_sortsAfterEveryDatedRow_newestChainPositionFirst() {
        val dated = planRow(entry(ShieldedActivityKindTag.RECEIVED, timestampMs = 1L), resolve)!!
        val pos9 = planShieldedHistoryRowOrSkip(received(1, 1_000L), CounterpartyOwnership.UNKNOWN, resolve, 9L)
        val pos2 = planShieldedHistoryRowOrSkip(received(2, 1_000L), CounterpartyOwnership.UNKNOWN, resolve, 2L)
        val noPos = planShieldedHistoryRowOrSkip(received(0xff, 1_000L), CounterpartyOwnership.UNKNOWN, resolve, null)
        val times = listOf(pos9, pos2, noPos).map { (it as ShieldedRowPlan.Row).entry.time }
        assertTrue(times.all { it < 0 })
        // ORDER BY time DESC: dated first, then position 9, 2, then the position-less row.
        assertEquals(listOf(dated.time) + times, (listOf(dated.time) + times).sortedDescending())
        // Stable: the same inputs give the same time; the account breaks a shared-entry tie.
        assertEquals(times[0], unknownDateSortTime(received(1, 1_000L), 9L))
        assertTrue(unknownDateSortTime(received(1, 1_000L, accountIndex = 1), 9L) != times[0])
        // An absurd position is treated as unknown rather than overflowing the band.
        assertTrue(unknownDateSortTime(received(1, 1_000L), Long.MAX_VALUE) < 0)
        // A dated entry keeps its time; the position is ignored.
        assertEquals(1L, (planShieldedHistoryRowOrSkip(entry(ShieldedActivityKindTag.RECEIVED, timestampMs = 1L), CounterpartyOwnership.OWN, resolve, 9L) as ShieldedRowPlan.Row).entry.time)
    }

    @Test
    fun unknownDateRow_isShieldedOnly() {
        val shieldedId = shieldedHistoryRowId(0, entryHex)
        assertTrue(isUnknownDateHistoryRow(shieldedId, unknownDateSortTime(received(1, 1L), 3L)))
        assertTrue(isUnknownDateHistoryRow(shieldedId, 0L))
        assertFalse(isUnknownDateHistoryRow(shieldedId, 1L))
        // L1 rows are never date-unknown, whatever their time.
        assertFalse(isUnknownDateHistoryRow("cd".repeat(32), 0L))
        assertFalse(isUnknownDateHistoryRow("cd".repeat(32), -5L))
    }

    @Test
    fun minNotePosition_joinsTheEntrysCmxsToTheNotes() {
        val cmxA = ByteArray(32) { 1 }
        val cmxB = ByteArray(32) { 2 }
        val positions = mapOf("01".repeat(32) to 40L, "02".repeat(32) to 12L)
        assertEquals(12L, minNotePositionOf(entry(2, noteCmxs = cmxA + cmxB), positions))
        assertEquals(40L, minNotePositionOf(entry(2, noteCmxs = cmxA + ByteArray(32) { 9 }), positions))
        // Outgoing-only (no own note), malformed list, or no notes: unknown.
        assertNull(minNotePositionOf(entry(2, noteCmxs = ByteArray(32) { 9 }), positions))
        assertNull(minNotePositionOf(entry(2, noteCmxs = cmxA.copyOf(31)), positions))
        assertNull(minNotePositionOf(entry(2), positions))
        assertNull(minNotePositionOf(entry(2, noteCmxs = cmxA), emptyMap()))
    }

    @Test
    fun undatedDetail_keepsTheUnknownTime() {
        assertEquals(0L, detailOf(received(1, 1_000L))!!.timestampMs)
    }

    // ── Own withdrawal ↔ Core receipt matching (dashwallet-ios CoreWithdrawalReceiptMatchPolicy) ──

    private val activityMs = 1_000_000_000L

    @Test
    fun aSingleReceipt_matchesDespiteTimeAndAmountSkew() {
        val receipts = listOf(CoreReceiptCandidate(1_950L, activityMs - 172_800_000L))
        assertEquals(0, selectCoreReceiptIndex(setOf(2_000L), activityMs, receipts))
    }

    @Test
    fun aReusedAddress_takesTheUniqueAmountAndTimeMatch() {
        val receipts = listOf(
            CoreReceiptCandidate(2_000L, activityMs - 172_800_000L),
            CoreReceiptCandidate(2_000L, activityMs + 60_000L)
        )
        assertEquals(1, selectCoreReceiptIndex(setOf(2_000L), activityMs, receipts))
    }

    @Test
    fun anAmbiguousReusedAddress_staysPending() {
        val receipts = listOf(
            CoreReceiptCandidate(2_000L, activityMs + 60_000L),
            CoreReceiptCandidate(2_000L, activityMs + 120_000L)
        )
        assertNull(selectCoreReceiptIndex(setOf(2_000L), activityMs, receipts))
    }

    @Test
    fun anUnknownTime_isNeverInTheWindow() {
        val receipts = listOf(CoreReceiptCandidate(5L, activityMs + 60_000L), CoreReceiptCandidate(6L, activityMs))
        assertNull(selectCoreReceiptIndex(emptySet(), 0L, receipts))
    }

    @Test
    fun expectedPayouts_areThePrincipalOrItLessTheCoreFee() {
        // Today's Core fee (27 360 duffs at the SDK's 144 duffs/byte), and the 190 duffs
        // (1 duff/byte) the wallet's withdrawals paid before SDK 5.2.0-int04.
        assertEquals(
            setOf(70_000L, 70_000L - withdrawalCoreFeeDuffs(), 70_000L - 190L),
            expectedWithdrawalPayoutsDuffs(70_000_000L)
        )
        assertEquals(42_640L, 70_000L - withdrawalCoreFeeDuffs())
        assertTrue(expectedWithdrawalPayoutsDuffs(0L).isEmpty())
    }

    @Test
    fun aShieldedToCoreMax_recordsMaxPlusTheCoreFee_andItsReceiptOfTheMaxMatches() {
        // D-60S4-01: a Max withdraws Max + the Core fee, like a typed amount; the recorded gross
        // is that sum and the recipient's receipt is the Max itself.
        val max = 970_639L
        val grossCredits = (max + withdrawalCoreFeeDuffs()) * 1_000L
        assertTrue(max in expectedWithdrawalPayoutsDuffs(grossCredits))
        assertEquals(
            setOf("max"),
            withdrawalsPaidOnCore(
                listOf(AwaitingCoreReceipt("max", activityMs, expectedWithdrawalPayoutsDuffs(grossCredits))),
                listOf(CoreReceiptCandidate(max, activityMs + 60_000L))
            )
        )
    }

    @Test
    fun onePayout_settlesAtMostOneWithdrawal_theOneItsAmountNames() {
        val first = AwaitingCoreReceipt("a", activityMs, setOf(50_000L))
        val second = AwaitingCoreReceipt("b", activityMs + 60_000L, setOf(70_000L))
        assertEquals(
            setOf("b"),
            withdrawalsPaidOnCore(listOf(first, second), listOf(CoreReceiptCandidate(70_000L, activityMs + 90_000L)))
        )
        // Neither amount: the earlier withdrawal takes it, the other stays pending.
        assertEquals(
            setOf("a"),
            withdrawalsPaidOnCore(listOf(second, first), listOf(CoreReceiptCandidate(1L, activityMs + 90_000L)))
        )
        assertEquals(emptySet<String>(), withdrawalsPaidOnCore(listOf(first, second), emptyList()))
    }

    // ── PR #1690 review (thepastaclaw) ─────────────────────────────────

    @Test
    fun withdrawal_showsTheRecordedGrossAsWithdrawn_andThePoolFeeOnly() {
        // Before protocol v14 the whole gross pays out, from v14 the Core fee is carved out of
        // it, and the entry does not say which: the gross is the amount withdrawn, no split.
        val gross = entry(ShieldedActivityKindTag.WITHDRAWAL, amountCredits = 5_000_000L, feeCredits = 1_000_000L)
        for (own in listOf(CounterpartyOwnership.OWN, CounterpartyOwnership.EXTERNAL)) {
            assertEquals("$own", -5_000L, planRow(gross, resolve, own)!!.valueSatoshis)
            val detail = detailOf(gross, own)!!
            assertEquals("$own", 5_000L, detail.principalDuffs)
            assertEquals("$own", R.string.transaction_details_amount_withdrawn, detail.titleRes)
            // The recorded pool fee only.
            assertEquals("$own", 1_000L, detail.feeDuffs)
        }
        // The Home row titles are unchanged.
        assertEquals(resolve(R.string.transaction_row_internal_transfer), planRow(gross, resolve)!!.title)
        assertEquals(
            resolve(R.string.transaction_row_status_sent),
            planRow(gross, resolve, CounterpartyOwnership.EXTERNAL)!!.title
        )
        // No recorded pool fee: no fee row, the principal is still the gross.
        val noFee = detailOf(gross.copy(feeCredits = null))!!
        assertEquals(5_000L, noFee.principalDuffs)
        assertNull(noFee.feeDuffs)
        // A gross below the Core fee is shown as recorded.
        val tiny = entry(ShieldedActivityKindTag.WITHDRAWAL, amountCredits = 100_000L, feeCredits = null)
        assertEquals(-100L, planRow(tiny, resolve)!!.valueSatoshis)
        assertEquals(100L, detailOf(tiny)!!.principalDuffs)
        // A restored kind 7 to a Core script records what left the pool, not a gross: as recorded.
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        val spend = entry(ShieldedActivityKindTag.SHIELDED_SPEND, counterparty = p2pkh, feeCredits = null)
        assertEquals(-5_000L, planRow(spend, resolve, CounterpartyOwnership.EXTERNAL)!!.valueSatoshis)
        // The payout matching still accepts the gross and the net: below today's Core fee only
        // the net of a withdrawal made at the pre-5.2.0-int04 rate (1 duff/byte, 190 duffs).
        assertEquals(setOf(5_000L, 5_000L - 190L), expectedWithdrawalPayoutsDuffs(gross.amountCredits))
    }

    @Test
    fun outgoingNonSendKinds_areNeverRebuiltFromNotes_theirOutgoingNotesAreOnlyChange() {
        // The restore deriver nets same-batch change out of a rho-linked spend: amount 0.
        // Its linked outgoing notes are the wallet's change, never what left the wallet.
        val changeNote = ByteArray(32) { 8 }
        val values = ShieldedNoteValues(own = emptyMap(), outgoing = mapOf("08".repeat(32) to 900_000L))
        val spend = ShieldedActivityKindTag.SHIELDED_SPEND
        val p2pkh = byteArrayOf(0x76, 0xa9.toByte(), 0x14) + hash + byteArrayOf(0x88.toByte(), 0xac.toByte())
        for (e in listOf(
            entry(spend, amountCredits = 0L, feeCredits = null, noteCmxs = changeNote),
            entry(spend, amountCredits = 0L, feeCredits = null, noteCmxs = changeNote, counterparty = ByteArray(43) { 3 }),
            entry(spend, amountCredits = 0L, feeCredits = null, noteCmxs = changeNote, counterparty = byteArrayOf(0) + hash),
            entry(spend, amountCredits = 0L, feeCredits = null, noteCmxs = changeNote, counterparty = p2pkh),
            entry(spend, amountCredits = 0L, feeCredits = null, noteCmxs = changeNote, identityId = ByteArray(32) { 5 }),
            entry(ShieldedActivityKindTag.UNSHIELD, amountCredits = 0L, noteCmxs = changeNote),
            entry(ShieldedActivityKindTag.WITHDRAWAL, amountCredits = 0L, noteCmxs = changeNote),
            entry(ShieldedActivityKindTag.IDENTITY_CREATE, amountCredits = 0L, noteCmxs = changeNote),
            entry(ShieldedActivityKindTag.IDENTITY_TOP_UP, amountCredits = 0L, noteCmxs = changeNote)
        )) {
            val label = "kind ${e.kindTag}"
            assertNull(label, reconstructedPrincipalCredits(e, true, values))
            for (own in listOf(CounterpartyOwnership.OWN, CounterpartyOwnership.EXTERNAL)) {
                assertEquals(
                    label,
                    ShieldedRowPlan.Skipped(ShieldedRowSkip.AMOUNT_UNKNOWN),
                    planShieldedHistoryRowOrSkip(e, own, resolve, noteValues = values)
                )
                assertNull(label, platformActivityDetailOf(e, own, noteValues = values))
            }
        }
        // A positive recorded amount is still shown as recorded.
        val recorded = entry(spend, amountCredits = 2_000_000L, feeCredits = null, noteCmxs = changeNote)
        assertEquals(-2_000L, planRow(recorded, resolve, CounterpartyOwnership.UNKNOWN)!!.valueSatoshis)
        assertEquals(2_000L, detailOf(recorded, CounterpartyOwnership.UNKNOWN)!!.principalDuffs)
        // A Sent (3) is still rebuilt from its outgoing note.
        assertEquals(
            900_000L,
            reconstructedPrincipalCredits(entry(ShieldedActivityKindTag.SENT, amountCredits = 0L, noteCmxs = changeNote), true, values)
        )
    }

    @Test
    fun aSendToTheWalletsOwnDefaultShieldedAddress_isASelfTransferWithNoRow() {
        val own = ByteArray(43) { 9 }
        val other = ByteArray(43) { 4 }
        val sent = ShieldedActivityKindTag.SENT
        val spend = ShieldedActivityKindTag.SHIELDED_SPEND
        // A Sent (3) and a 7 to the own default address: no row, no detail, in a snapshot too.
        for (e in listOf(entry(sent, counterparty = own.copyOf()), entry(spend, counterparty = own.copyOf()))) {
            val label = "kind ${e.kindTag}"
            assertTrue(label, paysOrchardAddress(e))
            assertTrue(label, isOwnShieldedAddressSpend(e, own))
            assertEquals(
                label,
                ShieldedRowPlan.Skipped(ShieldedRowSkip.KIND_NOT_SHOWN),
                planShieldedHistoryRowOrSkip(e, CounterpartyOwnership.UNKNOWN, resolve, ownShieldedAddress = own)
            )
            assertNull(label, platformActivityDetailOf(e, CounterpartyOwnership.UNKNOWN, ownShieldedAddress = own))
            val plan = planShieldedHistoryRows(listOf(e), { CounterpartyOwnership.UNKNOWN }, resolve, ownShieldedAddress = own)
            assertTrue(label, plan.rows.isEmpty())
            assertEquals(label, mapOf(ShieldedRowSkip.KIND_NOT_SHOWN to 1), plan.skipped)
        }
        // To another address: a full send.
        for (e in listOf(entry(sent, counterparty = other), entry(spend, counterparty = other))) {
            val label = "kind ${e.kindTag}"
            assertFalse(label, isOwnShieldedAddressSpend(e, own))
            val row = (
                planShieldedHistoryRowOrSkip(e, CounterpartyOwnership.UNKNOWN, resolve, ownShieldedAddress = own)
                    as ShieldedRowPlan.Row
                ).entry
            assertEquals(label, -5_000L, row.valueSatoshis)
            assertNotNull(label, platformActivityDetailOf(e, CounterpartyOwnership.UNKNOWN, ownShieldedAddress = own))
        }
        // Only sends to an Orchard address are matched: a Received with that counterparty, a 7
        // that is not outgoing, and a null (not read) or malformed own address never match.
        assertFalse(isOwnShieldedAddressSpend(entry(ShieldedActivityKindTag.RECEIVED, counterparty = own.copyOf()), own))
        assertFalse(
            isOwnShieldedAddressSpend(entry(spend, counterparty = own.copyOf(), direction = ShieldedActivityDirection.INTERNAL), own)
        )
        assertFalse(isOwnShieldedAddressSpend(entry(sent, counterparty = own.copyOf()), null))
        assertFalse(isOwnShieldedAddressSpend(entry(sent, counterparty = ByteArray(0)), ByteArray(0)))
        assertFalse(paysOrchardAddress(entry(ShieldedActivityKindTag.RECEIVED)))
        assertFalse(paysOrchardAddress(entry(spend, counterparty = byteArrayOf(0) + hash)))
    }

    @Test
    fun restoredRhoLinkedSpend_withNoTarget_isAnUnresolvedShieldedSpend() {
        val e = entry(ShieldedActivityKindTag.SHIELDED_SPEND, feeCredits = null, timestampMs = 0L)
        val row = planRow(e, resolve, CounterpartyOwnership.UNKNOWN)!!
        assertEquals(resolve(R.string.transaction_row_shielded_spend), row.title)
        assertEquals(resolve(R.string.transaction_route_shielded), row.routeLabel)
        assertEquals(-5_000L, row.valueSatoshis)
        assertFalse(row.signless)
        val detail = detailOf(e, CounterpartyOwnership.UNKNOWN)!!
        assertEquals(5_000L, detail.principalDuffs)
        assertNull(detail.feeDuffs)
        assertTrue(detail.restoredSpend)
        assertNull(detail.toAddress)
        assertEquals(CounterpartyQuery.NotNeeded, counterpartyQueryFor(e) { null })
        // A self-transfer stays hidden.
        assertNull(planRow(e.copy(direction = ShieldedActivityDirection.INTERNAL), resolve, CounterpartyOwnership.UNKNOWN))
    }

    @Test
    fun sent_namesNoFromBalance_otherSpendsToSomeoneElseDo() {
        assertNull(detailOf(entry(ShieldedActivityKindTag.SENT), CounterpartyOwnership.UNKNOWN)!!.fromBalanceRes)
        for (tag in listOf(ShieldedActivityKindTag.UNSHIELD, ShieldedActivityKindTag.IDENTITY_TOP_UP)) {
            assertEquals(
                "tag $tag",
                R.string.external_send_balance_name_shielded,
                detailOf(entry(tag), CounterpartyOwnership.EXTERNAL)!!.fromBalanceRes
            )
        }
    }

    @Test
    fun foreignIdentityFunding_namesTheIdentityAsItsRecipient() {
        val id = ByteArray(32) { (it + 1).toByte() }
        val base58 = org.bitcoinj.core.Base58.encode(id)
        val topUp = entry(ShieldedActivityKindTag.IDENTITY_TOP_UP, identityId = id, counterparty = id)
        val spend = entry(ShieldedActivityKindTag.SHIELDED_SPEND, identityId = id)
        for (e in listOf(topUp, spend)) {
            for (own in listOf(CounterpartyOwnership.EXTERNAL, CounterpartyOwnership.UNKNOWN)) {
                val label = "tag ${e.kindTag} $own"
                val row = planRow(e, resolve, own)!!
                assertEquals(label, resolve(R.string.transaction_row_status_sent), row.title)
                assertEquals(label, shortenForRow(base58), row.routeLabel)
                val detail = detailOf(e, own)!!
                assertEquals(label, base58, detail.toAddress)
                assertNull(label, detail.ownAddress)
                assertNull(label, detail.identityId)
                assertEquals(label, shortenForRow(base58), platformActivityTypeText(detail, resolve))
            }
        }
        // An own top-up names balances, not a recipient.
        assertNull(detailOf(topUp, CounterpartyOwnership.OWN)!!.toAddress)
        assertEquals(resolve(R.string.transaction_route_shielded), planRow(topUp, resolve)!!.routeLabel)
    }

    /** An undated Sent (the restore's OVK-recovered foreign output) linking one note of cmx 32 × [idByte]. */
    private fun restoredSent(idByte: Int, amountCredits: Long, timestampMs: Long = 0L) = entry(
        ShieldedActivityKindTag.SENT,
        amountCredits = amountCredits,
        feeCredits = null,
        id = "%02x".format(idByte).repeat(32),
        timestampMs = timestampMs,
        counterparty = ByteArray(43) { 9 },
        noteCmxs = ByteArray(32) { idByte.toByte() }
    )

    @Test
    fun restoredCoreToForeignShielded_sentMatchingALock_isKept() {
        // Ambiguous without SDK provenance (dashpay/platform#6566): an undated,
        // OVK-recovered Sent of exactly a lock's note value is never hidden, so
        // a restored Core -> someone else's Shielded payment shows both rows.
        val note = 49_980_000L
        val sent = restoredSent(0x21, note)
        val ovk = ovkRecovered(sent)
        assertEquals(emptySet<String>(), ownShieldReceivedDuplicates(listOf(sent), listOf(note), ovk))
        // The lock stays available to a Received of its value, whatever the order.
        val received = received(0x7f, note)
        val both = ovkRecovered(sent, received)
        assertEquals(
            setOf(shieldedHistoryRowId(0, received.id)),
            ownShieldReceivedDuplicates(listOf(sent, received), listOf(note), both)
        )
        assertEquals(
            setOf(shieldedHistoryRowId(0, received.id)),
            ownShieldReceivedDuplicates(listOf(received, sent), listOf(note), both)
        )
        // The planner keeps the Sent row.
        val plan = planShieldedHistoryRows(
            listOf(sent),
            { CounterpartyOwnership.UNKNOWN },
            resolve,
            ownShieldReceivedDuplicates(listOf(sent), listOf(note), ovk)
        )
        assertEquals(1, plan.rows.size)
        assertTrue(plan.skipped.isEmpty())
    }

    // ── Identity Shielded (MO-1269) ──────────────────────────────────────

    private val identityAccount = ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE
    private val identityAddress = ByteArray(43) { 0x11 }
    private val walletAddress = ByteArray(43) { 0x22 }
    private val paidNote = ByteArray(32) { 0x33 }
    private val changeNote = ByteArray(32) { 0x44 }

    /**
     * The paying account's send: its outputs are the paid note and its change; with
     * [spentNotes] it records the notes it spent (a pool transfer), without them it is a shield
     * paying the address from Platform or an identity.
     */
    private fun ownSend(
        fromAccount: Int,
        to: ByteArray,
        id: String = "aa".repeat(32),
        spentNotes: Boolean = true
    ) = entry(
        ShieldedActivityKindTag.SENT,
        amountCredits = 5_000_000L,
        id = id,
        accountIndex = fromAccount,
        counterparty = to,
        noteCmxs = paidNote + changeNote
    ).copy(spentNullifiers = if (spentNotes) ByteArray(32) { 0x55 } else ByteArray(0))

    /** The receiving account's Received of the paid note. */
    private fun ownReceipt(toAccount: Int, id: String = "bb".repeat(32), note: ByteArray = paidNote) = entry(
        ShieldedActivityKindTag.RECEIVED,
        amountCredits = 5_000_000L,
        feeCredits = null,
        id = id,
        accountIndex = toAccount,
        direction = ShieldedActivityDirection.IN,
        noteCmxs = note
    )

    private fun planOwn(entries: List<ShieldedActivityEntry>, ownShieldedAddress: ByteArray? = walletAddress) =
        planShieldedHistoryRows(entries, { CounterpartyOwnership.OWN }, resolve, ownShieldedAddress = ownShieldedAddress)

    @Test
    fun shieldedToIdentityShielded_isOneInternalTransfer_notASendToSomeoneElse() {
        val entries = listOf(ownSend(0, identityAddress), ownReceipt(identityAccount))
        val plan = planOwn(entries)

        val row = plan.rows.single()
        assertEquals("shielded:0:${"aa".repeat(32)}", row.rowId)
        assertEquals(resolve(R.string.transaction_row_internal_transfer), row.title)
        assertEquals(TxDisplayCacheEntry.ICON_INTERNAL, row.iconType)
        assertTrue(row.signless)
        assertEquals(-5_000L, row.valueSatoshis)
        assertEquals(resolve(R.string.transaction_route_shielded_to_identity_shielded), row.routeLabel)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_SENT or TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, row.filterFlags)
        assertEquals(mapOf(ShieldedRowSkip.OWN_ACCOUNT_TRANSFER to 1), plan.skipped)

        val roles = ownShieldedAccountTransfers(entries)
        val detail = platformActivityDetailOf(
            entries[0], CounterpartyOwnership.UNKNOWN,
            ownTransfer = roles[shieldedHistoryRowId(0, "aa".repeat(32))]
        )!!
        assertEquals(R.string.external_send_balance_name_shielded, detail.fromBalanceRes)
        assertEquals(R.string.username_pay_source_identity_shielded, detail.toBalanceRes)
        assertEquals(row.routeLabel, platformActivityTypeText(detail, resolve))
        assertNull(detail.toAddress)
        assertNull(detail.toRecipient)
        assertTrue(detail.signless)
        // The receiving half has no sheet of its own.
        assertNull(
            platformActivityDetailOf(
                entries[1], CounterpartyOwnership.UNKNOWN,
                ownTransfer = roles[shieldedHistoryRowId(identityAccount, "bb".repeat(32))]
            )
        )
    }

    @Test
    fun identityShieldedToShielded_isOneInternalTransfer_notAPlainReceipt() {
        // The identity account pays account 0's default address; account 0's Received of the
        // note alone would read as income.
        val entries = listOf(ownSend(identityAccount, walletAddress), ownReceipt(0))
        val row = planOwn(entries).rows.single()
        assertEquals("shielded:$identityAccount:${"aa".repeat(32)}", row.rowId)
        assertEquals(resolve(R.string.transaction_row_internal_transfer), row.title)
        assertEquals(resolve(R.string.transaction_route_identity_shielded_to_shielded), row.routeLabel)
        val detail = platformActivityDetailOf(
            entries[0], CounterpartyOwnership.UNKNOWN, ownShieldedAddress = walletAddress,
            ownTransfer = ownShieldedAccountTransfers(entries)[shieldedHistoryRowId(identityAccount, "aa".repeat(32))]
        )!!
        assertEquals(row.routeLabel, platformActivityTypeText(detail, resolve))
        assertEquals(R.string.username_pay_source_identity_shielded, detail.fromBalanceRes)
        assertEquals(R.string.external_send_balance_name_shielded, detail.toBalanceRes)
    }

    @Test
    fun withoutItsReceivingHalf_aSendShowsAsToday() {
        // Not linked (the receiving account has not recorded the note yet): no guess.
        val toIdentity = planOwn(listOf(ownSend(0, identityAddress))).rows.single()
        assertEquals(resolve(R.string.transaction_row_status_sent), toIdentity.title)
        // A Received of another note, or of the same account, links nothing.
        assertEquals(2, planOwn(listOf(ownSend(0, identityAddress), ownReceipt(identityAccount, note = ByteArray(32) { 9 }))).rows.size)
        assertEquals(
            emptyMap<String, OwnShieldedTransferRole>(),
            ownShieldedAccountTransfers(listOf(ownSend(0, identityAddress), ownReceipt(0)))
        )
    }

    @Test
    fun identityShieldedToShielded_withoutItsReceipt_showsItsStatus() {
        // It pays account 0's own address, so it is known as a move without its Received, which a
        // failed one never gets.
        for ((status, text) in mapOf(
            ShieldedActivityStatus.PENDING to resolve(R.string.transaction_row_status_pending),
            ShieldedActivityStatus.FAILED to resolve(R.string.transaction_row_status_failed),
            ShieldedActivityStatus.UNKNOWN to resolve(R.string.transaction_row_status_unknown),
            ShieldedActivityStatus.CONFIRMED to ""
        )) {
            val send = ownSend(identityAccount, walletAddress).copy(status = status)
            val row = planOwn(listOf(send)).rows.single()
            assertEquals("$status", resolve(R.string.transaction_row_internal_transfer), row.title)
            assertEquals("$status", text, row.statusText)
            assertEquals("$status", status == ShieldedActivityStatus.FAILED, row.hasErrors)
            val detail = platformActivityDetailOf(
                send, CounterpartyOwnership.UNKNOWN, ownShieldedAddress = walletAddress,
                ownTransfer = ownShieldedAccountTransfers(listOf(send), walletAddress)
                    [shieldedHistoryRowId(identityAccount, "aa".repeat(32))]
            )!!
            assertEquals(R.string.username_pay_source_identity_shielded, detail.fromBalanceRes)
            assertEquals(R.string.external_send_balance_name_shielded, detail.toBalanceRes)
        }
        // Account 0 paying its own address is still change of its own: no row. Nor is there one
        // for an identity account's record that spent no notes.
        assertTrue(planOwn(listOf(ownSend(0, walletAddress))).rows.isEmpty())
        assertTrue(planOwn(listOf(ownSend(identityAccount, walletAddress, spentNotes = false))).rows.isEmpty())
    }

    @Test
    fun aRestoredSendLargerThanItsReceipt_isNoOwnTransfer_andHidesNothing() {
        // A restore merges the sends of one block: 1 to the other own account and 2 to someone
        // else are one Sent of 3, and the own account's Received of 1.
        for ((from, address, to) in listOf(
            Triple(0, identityAddress, identityAccount),
            Triple(identityAccount, walletAddress, 0)
        )) {
            val merged = ownSend(from, address).copy(
                amountCredits = 15_000_000L,
                noteCmxs = paidNote + ByteArray(32) { 0x66 } + changeNote,
                timestampMs = 0L
            )
            val entries = listOf(merged, ownReceipt(to))
            assertTrue("from $from", ownShieldedAccountTransfers(entries, walletAddress).isEmpty())
            val rows = planOwn(entries).rows.associateBy { it.rowId }
            assertEquals("from $from", 2, rows.size)
            val sent = rows.getValue("shielded:$from:${"aa".repeat(32)}")
            assertEquals(resolve(R.string.transaction_row_status_sent), sent.title)
            assertEquals(-15_000L, sent.valueSatoshis)
            val received = rows.getValue("shielded:$to:${"bb".repeat(32)}")
            assertEquals(resolve(R.string.transaction_row_status_received), received.title)
        }
    }

    @Test
    fun aRestoredIdentitySend_whoseSpentNotesAreUnknown_keepsItsRow_besideItsReceipt() {
        // The restore scan could not link the notes it spent (or left a malformed list): unknown,
        // not "spent none". It is linked to no receipt, so both show and neither hides the other.
        val restored = ownSend(identityAccount, walletAddress).copy(timestampMs = 0L)
        val merged = restored.copy(
            amountCredits = 15_000_000L,
            noteCmxs = paidNote + ByteArray(32) { 0x66 } + changeNote
        )
        for (send in listOf(restored, merged)) {
            for (nullifiers in listOf(ByteArray(0), ByteArray(31))) {
                val entries = listOf(send.copy(spentNullifiers = nullifiers), ownReceipt(0))
                assertTrue(ownShieldedAccountTransfers(entries, walletAddress).isEmpty())
                val rows = planOwn(entries).rows.associateBy { it.rowId }
                assertEquals(2, rows.size)
                val sent = rows.getValue("shielded:$identityAccount:${"aa".repeat(32)}")
                assertEquals(resolve(R.string.transaction_row_status_sent), sent.title)
                assertEquals(-send.amountCredits / 1_000L, sent.valueSatoshis)
                val received = rows.getValue("shielded:0:${"bb".repeat(32)}")
                assertEquals(resolve(R.string.transaction_row_status_received), received.title)
                // The row opens its sheet.
                val detail = platformActivityDetailOf(
                    entries[0], CounterpartyOwnership.UNKNOWN, ownShieldedAddress = walletAddress
                )!!
                assertEquals(send.amountCredits / 1_000L, detail.principalDuffs)
            }
        }
        // Without a recorded principal it takes the value of the note it paid, or has no row
        // because its amount is unknown, not because it moved nothing.
        val noPrincipal = restored.copy(amountCredits = 0L, spentNullifiers = ByteArray(0))
        val values = ShieldedNoteValues(emptyMap(), mapOf("33".repeat(32) to 5_000_000L))
        val rebuilt = planShieldedHistoryRowOrSkip(
            noPrincipal, CounterpartyOwnership.UNKNOWN, resolve, noteValues = values, ownShieldedAddress = walletAddress
        ) as ShieldedRowPlan.Row
        assertEquals(-5_000L, rebuilt.entry.valueSatoshis)
        assertEquals(mapOf(ShieldedRowSkip.AMOUNT_UNKNOWN to 1), planOwn(listOf(noPrincipal)).skipped)
        // Account 0's restored send to its own address is still its own change.
        assertTrue(planOwn(listOf(restored.copy(accountIndex = 0, spentNullifiers = ByteArray(0)))).rows.isEmpty())
    }

    @Test
    fun aShieldPayingTheIdentitysAddress_isNoOwnTransfer_itsReceiptStays() {
        // An External Send from Platform or an identity to the user's own Identity Shielded
        // address: the SDK records a Sent that spent no notes. Not Shielded → Identity Shielded.
        val entries = listOf(ownSend(0, identityAddress, spentNotes = false), ownReceipt(identityAccount))
        assertTrue(ownShieldedAccountTransfers(entries).isEmpty())
        val plan = planOwn(entries)
        assertEquals(2, plan.rows.size)
        assertTrue(plan.rows.none { it.title == resolve(R.string.transaction_row_internal_transfer) })
        // A malformed nullifier list proves nothing either.
        val malformed = listOf(ownSend(0, identityAddress).copy(spentNullifiers = ByteArray(31)), ownReceipt(identityAccount))
        assertTrue(ownShieldedAccountTransfers(malformed).isEmpty())
    }

    @Test
    fun aSendWithNoRecordedPrincipal_isNotLinked_soItsReceiptStays() {
        // A restored ShieldedSpend (7) to an Orchard address: commitments and spent nullifiers
        // match, but no principal (its row is skipped AMOUNT_UNKNOWN). The receipt must stay.
        val restored = entry(
            ShieldedActivityKindTag.SHIELDED_SPEND,
            amountCredits = 0L,
            feeCredits = null,
            id = "aa".repeat(32),
            timestampMs = 0L,
            counterparty = identityAddress,
            noteCmxs = paidNote + changeNote
        ).copy(spentNullifiers = ByteArray(32) { 0x55 })
        val entries = listOf(restored, ownReceipt(identityAccount))
        assertTrue(ownShieldedAccountTransfers(entries).isEmpty())
        val rows = planOwn(entries).rows
        assertEquals(listOf("shielded:$identityAccount:${"bb".repeat(32)}"), rows.map { it.rowId })
        // A Sent whose amount only notes could rebuild: not linked either.
        val unrecordedSent = ownSend(0, identityAddress).copy(amountCredits = 0L)
        assertTrue(ownShieldedAccountTransfers(listOf(unrecordedSent, ownReceipt(identityAccount))).isEmpty())
    }

    @Test
    fun aReceiptOfSeveralNotes_linksOnlyTheSendListingThemAll() {
        val second = ByteArray(32) { 0x66 }
        val send = ownSend(0, identityAddress).copy(noteCmxs = paidNote + second + changeNote)
        val other = ownSend(0, identityAddress, id = "cc".repeat(32)).copy(noteCmxs = paidNote)
        val receipt = ownReceipt(identityAccount, note = paidNote + second)
        val roles = ownShieldedAccountTransfers(listOf(send, other, receipt))
        assertEquals(OwnShieldedTransferRole.Paid(identityAccount), roles[shieldedHistoryRowId(0, "aa".repeat(32))])
        assertNull(roles[shieldedHistoryRowId(0, "cc".repeat(32))])
    }

    @Test
    fun anAmbiguousLink_isLeftAsItIs() {
        // Two sends of other accounts both list the note: which one paid it is not told.
        val entries = listOf(
            ownSend(0, identityAddress, id = "aa".repeat(32)),
            ownSend(identityAccount + 1, identityAddress, id = "cc".repeat(32)),
            ownReceipt(identityAccount)
        )
        assertTrue(ownShieldedAccountTransfers(entries).isEmpty())
        // One send, two Receiveds of the same note: left as is too.
        val twice = listOf(ownSend(0, identityAddress), ownReceipt(identityAccount), ownReceipt(identityAccount + 1, id = "dd".repeat(32)))
        assertTrue(ownShieldedAccountTransfers(twice).isEmpty())
    }

    @Test
    fun usernamePaymentsInAndOutOfIdentityShielded_areUnchanged() {
        // A receipt from someone else: no send of this wallet lists its note.
        val receipt = ownReceipt(identityAccount)
        val receiptRow = planOwn(listOf(receipt)).rows.single()
        assertEquals(resolve(R.string.username_pay_source_identity_shielded), receiptRow.routeLabel)
        assertEquals(resolve(R.string.transaction_row_status_received), receiptRow.title)
        // A payment to someone else's username from Identity Shielded: still named after them.
        val tip = ShieldedTipRecipient(
            addressHex = identityAddress.joinToString("") { "%02x".format(it) },
            identityId = "recipient-id",
            username = "bob",
            displayName = null,
            updatedAtMs = 0L,
            firstRecordedAtMs = 0L
        )
        val send = ownSend(identityAccount, identityAddress)
        val row = (
            planShieldedHistoryRowOrSkip(send, CounterpartyOwnership.UNKNOWN, resolve, tipRecipient = tip) as ShieldedRowPlan.Row
            ).entry
        assertEquals("recipient-id", row.contactUserId)
    }

    @Test
    fun movesOutOfAndIntoIdentityShielded_nameItsBalance() {
        val out = mapOf(
            ShieldedActivityKindTag.UNSHIELD to (R.string.username_pay_source_identity_shielded to R.string.external_send_balance_name_platform),
            ShieldedActivityKindTag.IDENTITY_TOP_UP to (R.string.username_pay_source_identity_shielded to R.string.external_send_balance_name_identity),
            ShieldedActivityKindTag.SHIELD to (R.string.external_send_balance_name_platform to R.string.username_pay_source_identity_shielded),
            ShieldedActivityKindTag.SHIELD_FROM_IDENTITY to (R.string.external_send_balance_name_identity to R.string.username_pay_source_identity_shielded)
        )
        for ((tag, fromTo) in out) {
            val detail = detailOf(entry(tag, accountIndex = identityAccount, identityId = ByteArray(32) { 1 }))!!
            assertEquals("tag $tag from", fromTo.first, detail.fromBalanceRes)
            assertEquals("tag $tag to", fromTo.second, detail.toBalanceRes)
            // The same entry of account 0 keeps "Shielded balance".
            val zero = detailOf(entry(tag, identityId = ByteArray(32) { 1 }))!!
            assertTrue("tag $tag", R.string.username_pay_source_identity_shielded != zero.fromBalanceRes)
            assertTrue("tag $tag", R.string.username_pay_source_identity_shielded != zero.toBalanceRes)
        }
        // An own withdrawal still awaiting its payout, out of Identity Shielded.
        val withdrawal = detailOf(entry(ShieldedActivityKindTag.WITHDRAWAL, accountIndex = identityAccount))!!
        assertEquals(R.string.username_pay_source_identity_shielded, withdrawal.fromBalanceRes)
        assertEquals(R.string.external_send_balance_name_core, withdrawal.toBalanceRes)
    }

    @Test
    fun movesOutOfAndIntoIdentityShielded_areRoutedByItsName_onTheRowAndInType() {
        val identityShielded = resolve(R.string.username_pay_source_identity_shielded)
        val kinds = listOf(
            ShieldedActivityKindTag.UNSHIELD, ShieldedActivityKindTag.WITHDRAWAL, ShieldedActivityKindTag.IDENTITY_TOP_UP,
            ShieldedActivityKindTag.IDENTITY_CREATE, ShieldedActivityKindTag.SHIELD,
            ShieldedActivityKindTag.SHIELD_FROM_ASSET_LOCK, ShieldedActivityKindTag.SHIELD_FROM_IDENTITY,
            ShieldedActivityKindTag.SHIELDED_SPEND
        )
        for (tag in kinds) {
            val e = entry(tag, accountIndex = identityAccount, identityId = ByteArray(32) { 1 })
            // Null: the kind has no row of its own.
            planRow(e, resolve)?.let { assertEquals("tag $tag", identityShielded, it.routeLabel) }
            detailOf(e)?.let { assertEquals("tag $tag", identityShielded, platformActivityTypeText(it, resolve)) }
            // The same entry of account 0 keeps its route.
            planRow(e.copy(accountIndex = 0), resolve)?.let { assertTrue("tag $tag", identityShielded != it.routeLabel) }
        }
        val shield = entry(ShieldedActivityKindTag.SHIELD, accountIndex = identityAccount)
        assertEquals(identityShielded, planRow(shield, resolve)!!.routeLabel)
        val unshield = entry(ShieldedActivityKindTag.UNSHIELD, accountIndex = identityAccount)
        assertEquals(identityShielded, planRow(unshield, resolve)!!.routeLabel)
        // A memo still wins, and a payment to someone else is still routed to their address.
        assertEquals("rent", planRow(unshield.copy(memo = "rent"), resolve)!!.routeLabel)
        val address = "tdash1kq2example0address0of0someone0else456789"
        val external = planShieldedHistoryRowOrSkip(
            unshield, CounterpartyOwnership.EXTERNAL, resolve, destinationAddress = address
        ) as ShieldedRowPlan.Row
        assertEquals(shortenForRow(address), external.entry.routeLabel)
        val sheet = platformActivityDetailOf(unshield, CounterpartyOwnership.EXTERNAL, address)!!
        assertEquals(shortenForRow(address), platformActivityTypeText(sheet, resolve))
        // With no address to show, the balance's name, on both.
        assertEquals(identityShielded, planRow(unshield, resolve, CounterpartyOwnership.EXTERNAL)!!.routeLabel)
        assertEquals(
            identityShielded,
            platformActivityTypeText(platformActivityDetailOf(unshield, CounterpartyOwnership.EXTERNAL)!!, resolve)
        )
    }

    @Test
    fun aMoveIntoIdentityShielded_isKnownByItsAddress_whilePendingAndAfterItFailed() {
        // Two identities' accounts: either is the wallet's own.
        val addresses = mapOf(identityAccount + 1 to ByteArray(43) { 0x12 }, identityAccount + 3 to identityAddress)
        fun plan(send: ShieldedActivityEntry, own: Map<Int, ByteArray> = addresses) = planShieldedHistoryRows(
            listOf(send), { CounterpartyOwnership.UNKNOWN }, resolve,
            ownShieldedAddress = walletAddress, identityShieldedAddresses = own
        ).rows.single()

        for (status in listOf(ShieldedActivityStatus.PENDING, ShieldedActivityStatus.FAILED, ShieldedActivityStatus.CONFIRMED)) {
            val send = ownSend(0, identityAddress).copy(status = status)
            val row = plan(send)
            assertEquals("$status", resolve(R.string.transaction_row_internal_transfer), row.title)
            assertTrue("$status", row.signless)
            val detail = platformActivityDetailOf(
                send, CounterpartyOwnership.UNKNOWN,
                ownTransfer = ownShieldedAccountTransfers(listOf(send), walletAddress, addresses).values.single()
            )!!
            assertEquals(R.string.external_send_balance_name_shielded, detail.fromBalanceRes)
            assertEquals(R.string.username_pay_source_identity_shielded, detail.toBalanceRes)
        }
        for ((account, address) in addresses) {
            assertEquals(
                OwnShieldedTransferRole.Paid(account),
                ownShieldedAccountTransfers(listOf(ownSend(0, address)), walletAddress, addresses).values.single()
            )
        }
        val sent = resolve(R.string.transaction_row_status_sent)
        val send = ownSend(0, identityAddress)
        // No identity account, or someone else's address (one byte off included): a send.
        assertEquals(sent, plan(send, own = emptyMap()).title)
        assertEquals(sent, plan(ownSend(0, ByteArray(43) { 0x77 })).title)
        assertEquals(sent, plan(ownSend(0, identityAddress.copyOf().also { it[42] = 0 })).title)
        // A restored send, which may be several merged, needs its receipt.
        assertEquals(sent, plan(send.copy(timestampMs = 0L)).title)
        // A shield paid by Platform or an identity spent no notes of Shielded.
        assertEquals(sent, plan(ownSend(0, identityAddress, spentNotes = false)).title)
        // The identity's account paying its own address is no move between the two.
        assertEquals(sent, plan(ownSend(identityAccount, identityAddress)).title)
        // With its receipt, the receipt names the account.
        val both = ownShieldedAccountTransfers(
            listOf(send, ownReceipt(identityAccount + 3)), walletAddress, addresses
        )
        assertEquals(OwnShieldedTransferRole.Paid(identityAccount + 3), both[shieldedHistoryRowId(0, "aa".repeat(32))])
    }

    @Test
    fun aPrivatePaymentToTheOwnUsername_isTheSameMove_andKeepsItsMemo() {
        val send = ownSend(0, identityAddress).copy(memo = "savings")
        val self = ShieldedTipRecipient(
            addressHex = identityAddress.joinToString("") { "%02x".format(it) },
            identityId = "own-id",
            username = "alice",
            displayName = null,
            updatedAtMs = 0L,
            firstRecordedAtMs = 0L
        )
        val row = planShieldedHistoryRows(
            listOf(send), { CounterpartyOwnership.UNKNOWN }, resolve, ownShieldedAddress = walletAddress,
            tipRecipient = { self }, identityShieldedAddresses = mapOf(identityAccount to identityAddress)
        ).rows.single()
        assertEquals(resolve(R.string.transaction_row_internal_transfer), row.title)
        assertEquals("savings", row.routeLabel)
        assertNull(row.contactUserId)
        val detail = platformActivityDetailOf(
            send, CounterpartyOwnership.UNKNOWN, tipRecipient = self,
            ownTransfer = OwnShieldedTransferRole.Paid(identityAccount)
        )!!
        assertEquals("savings", detail.memo)
        assertEquals("savings", platformActivityTypeText(detail, resolve))
        assertNull(detail.toRecipient)
    }
}
