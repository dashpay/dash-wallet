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

import de.schildbach.wallet.database.entity.ShieldedNoteFirstSeen
import de.schildbach.wallet.database.entity.ShieldedTipRecipient
import de.schildbach.wallet.database.entity.TxDisplayCacheEntry
import de.schildbach.wallet_test.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MO-1248: History's names for private payments and first-seen dates for receipts. */
class ShieldedHistoryNamesAndDatesTest {
    private val resolve: (Int) -> String = { res ->
        if (res == R.string.shielded_history_sent_to) "Sent to %1\$s" else "res:$res"
    }

    private val aliceAddress = ByteArray(43) { 7 }
    private val aliceAddressHex = "07".repeat(43)
    private val alice = ShieldedTipRecipient(aliceAddressHex, "AliceIdentityBase58", "alice", "Alice A", 1L)

    private fun cmx(b: Int) = ByteArray(32) { b.toByte() }
    private fun cmxHex(b: Int) = "%02x".format(b).repeat(32)

    private fun entry(
        id: String,
        kindTag: Int,
        direction: ShieldedActivityDirection,
        timestampMs: Long = 0L,
        counterparty: ByteArray = ByteArray(0),
        noteCmxs: ByteArray = ByteArray(0),
        accountIndex: Int = 0,
        status: ShieldedActivityStatus = ShieldedActivityStatus.CONFIRMED
    ) = ShieldedActivityEntry(
        id = id,
        direction = direction,
        timestampMs = timestampMs,
        memo = null,
        kindTag = kindTag,
        accountIndex = accountIndex,
        amountCredits = 1_000_000_000L,
        feeCredits = 10_000_000L,
        status = status,
        counterparty = counterparty,
        noteCmxs = noteCmxs
    )

    private fun sent(id: String, counterparty: ByteArray = aliceAddress, timestampMs: Long = 5_000L) =
        entry(id, ShieldedActivityKindTag.SENT, ShieldedActivityDirection.OUT, timestampMs, counterparty)

    private fun received(id: String, noteByte: Int, accountIndex: Int = 0, timestampMs: Long = 0L) =
        entry(
            id,
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityDirection.IN,
            timestampMs,
            noteCmxs = cmx(noteByte),
            accountIndex = accountIndex
        )

    private fun row(plan: ShieldedRowPlan) = (plan as ShieldedRowPlan.Row).entry

    // ── Names ────────────────────────────────────────────────────────────

    @Test
    fun aSentRow_isNamedFromTheRecord_byItsAddress_andCarriesTheRecipientForTheirProfile() {
        val entry = sent("01".repeat(32))
        val recipient = tipRecipientFor(entry, mapOf(aliceAddressHex to listOf(alice)))
        assertEquals(alice, recipient)

        val row = row(planShieldedHistoryRowOrSkip(entry, CounterpartyOwnership.UNKNOWN, resolve, tipRecipient = recipient))
        assertEquals("Sent to Alice A", row.title)
        assertEquals("AliceIdentityBase58", row.contactUserId)
        // Not rendered as a Core contact row (which shows the name alone).
        assertNull(row.contactUsername)
        assertEquals(-1_000_000L, row.valueSatoshis)
        assertEquals(5_000L, row.time)
    }

    @Test
    fun aNamedPaymentsType_isTheBalanceItWasPaidFrom_notTheAddress() {
        val address = "tdash1zexample0orchard0address0of0alice0abcd"
        val balances = mapOf(
            0 to R.string.transaction_route_shielded,
            ShieldedBalanceServiceImpl.SHIELDED_IDENTITY_ACCOUNT_BASE to R.string.username_pay_source_identity_shielded
        )
        balances.forEach { (account, name) ->
            val entry = sent("01".repeat(32)).copy(accountIndex = account)
            fun detail(entry: ShieldedActivityEntry, recipient: ShieldedTipRecipient?) = checkNotNull(
                platformActivityDetailOf(entry, CounterpartyOwnership.UNKNOWN, address, tipRecipient = recipient)
            )

            val named = detail(entry, alice)
            assertEquals("res:$name", platformActivityTypeText(named, resolve))
            assertEquals("the full address keeps its own row", address, named.toAddress)
            // Without a record, the shortened address as before; a memo wins in both.
            assertEquals(shortenForRow(address), platformActivityTypeText(detail(entry, null), resolve))
            val withMemo = entry.copy(memo = "rent")
            assertEquals("rent", platformActivityTypeText(detail(withMemo, alice), resolve))
            assertEquals("rent", platformActivityTypeText(detail(withMemo, null), resolve))
            // The Home row's pill is unchanged.
            val row = row(
                planShieldedHistoryRowOrSkip(
                    entry,
                    CounterpartyOwnership.UNKNOWN,
                    resolve,
                    destinationAddress = address,
                    tipRecipient = alice
                )
            )
            assertEquals(shortenForRow(address), row.routeLabel)
        }
    }

    @Test
    fun aRecipientWithoutADisplayName_isNamedByUsername() {
        val entry = sent("01".repeat(32))
        val recipient = alice.copy(displayName = null)
        val row = row(planShieldedHistoryRowOrSkip(entry, CounterpartyOwnership.UNKNOWN, resolve, tipRecipient = recipient))
        assertEquals("Sent to alice", row.title)
    }

    @Test
    fun anUnknownAddress_keepsTheGenericSent_andNoRecipient() {
        val entry = sent("01".repeat(32), counterparty = ByteArray(43) { 9 })
        assertNull(tipRecipientFor(entry, mapOf(aliceAddressHex to listOf(alice))))

        val row = row(planShieldedHistoryRowOrSkip(entry, CounterpartyOwnership.UNKNOWN, resolve, tipRecipient = null))
        assertEquals("res:${R.string.transaction_row_status_sent}", row.title)
        assertNull(row.contactUserId)
    }

    @Test
    fun anAddressRecordedForTwoIdentities_namesNeither_andListsForNeitherProfile() {
        // Two profiles can publish one Orchard address: the Sent row does not say which was paid.
        val bob = ShieldedTipRecipient(aliceAddressHex, "BobIdentityBase58", "bob", null, 2L)
        val entry = sent("01".repeat(32))
        assertNull(tipRecipientFor(entry, mapOf(aliceAddressHex to listOf(alice, bob))))

        val records = listOf(alice, bob).groupBy { it.addressHex }
        val row = planShieldedHistoryRows(
            listOf(entry),
            { CounterpartyOwnership.UNKNOWN },
            resolve,
            tipRecipient = { tipRecipientFor(it, records) }
        ).rows.single()
        assertEquals("res:${R.string.transaction_row_status_sent}", row.title)
        assertNull(row.contactUserId)
    }

    @Test
    fun anOlderSentRow_fromBeforeTheRecord_staysGeneric_whileTheNewOneIsNamed() {
        // Alice's record was first written at 3_000: the payment it was made for is recorded
        // by the SDK just after it; a send to the same address at 1_000 paid someone else.
        val record = alice.copy(updatedAtMs = 3_000L, firstRecordedAtMs = 3_000L)
        val records = mapOf(aliceAddressHex to listOf(record))
        assertNull(tipRecipientFor(sent("01".repeat(32), timestampMs = 1_000L), records))
        assertEquals(record, tipRecipientFor(sent("02".repeat(32), timestampMs = 3_000L), records))
        assertEquals(record, tipRecipientFor(sent("03".repeat(32), timestampMs = 3_005L), records))
        // A restored (undated) send is never named.
        assertNull(tipRecipientFor(sent("04".repeat(32), timestampMs = 0L), records))
    }

    @Test
    fun aRowBetweenTwoIdentitiesRecords_isNamedAfterTheOnlyOneRecordedBeforeIt_andLaterRowsAfterNeither() {
        val bob = ShieldedTipRecipient(aliceAddressHex, "BobIdentityBase58", "bob", null, 100L, firstRecordedAtMs = 100L)
        val laterAlice = alice.copy(updatedAtMs = 300L, firstRecordedAtMs = 300L)
        val records = mapOf(aliceAddressHex to listOf(bob, laterAlice))
        assertNull("before both records", tipRecipientFor(sent("01".repeat(32), timestampMs = 50L), records))
        assertEquals("only Bob recorded before it", bob, tipRecipientFor(sent("02".repeat(32), timestampMs = 200L), records))
        assertNull("both recorded before it: ambiguous", tipRecipientFor(sent("03".repeat(32), timestampMs = 400L), records))
    }

    @Test
    fun onlySendsAreNamed_aReceiptNeverNamesAPayer() {
        val receipt = entry(
            "02".repeat(32),
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityDirection.IN,
            timestampMs = 1L,
            counterparty = aliceAddress
        )
        assertNull(tipRecipientFor(receipt, mapOf(aliceAddressHex to listOf(alice))))
        // Even handed a record, the planner does not name a receipt.
        val row = row(planShieldedHistoryRowOrSkip(receipt, CounterpartyOwnership.UNKNOWN, resolve, tipRecipient = alice))
        assertEquals("res:${R.string.transaction_row_status_received}", row.title)
        assertNull(row.contactUserId)
    }

    @Test
    fun aReplacedSentRow_underAnotherEntryId_isStillNamed_byItsAddress() {
        // platform#6886 may retire a send row and write a corrected one under another id.
        val records = mapOf(aliceAddressHex to listOf(alice))
        val plan = planShieldedHistoryRows(
            listOf(sent("0a".repeat(32))),
            { CounterpartyOwnership.UNKNOWN },
            resolve,
            tipRecipient = { tipRecipientFor(it, records) }
        )
        assertEquals("Sent to Alice A", plan.rows.single().title)
        assertEquals("shielded:0:${"0a".repeat(32)}", plan.rows.single().rowId)
    }

    @Test
    fun theRecord_isTheReviewedRecipient_withTheConfirmedNames() {
        val review = ContactTipReview(
            "ab".repeat(32),
            org.dashfoundation.dashsdk.wallet.ShieldedTipReview(
                org.dashfoundation.dashsdk.wallet.ShieldedTipRecipient(ByteArray(32) { 1 }, aliceAddress),
                org.dashfoundation.dashsdk.wallet.ShieldedTipRecipientChange.Unchanged,
                false
            ),
            ShieldedPaySource.SHIELDED
        )
        val plan = ShieldedSpendPlan.Planned(sdkTransferPlan(feeCredits = 1_000, recipientCredits = 5_000_000), "ab".repeat(32))
        val request = ShieldedTipSendRequest(ShieldedPaySource.SHIELDED, "@alice", null, review, plan, displayName = "Alice A")

        val record = shieldedTipRecipientOf(request, 42L)
        assertEquals(
            ShieldedTipRecipient(aliceAddressHex, org.bitcoinj.core.Base58.encode(ByteArray(32) { 1 }), "alice", "Alice A", 42L),
            record
        )
        // A display name that is only the username again is not kept.
        val same = ShieldedTipSendRequest(ShieldedPaySource.SHIELDED, "alice", null, review, plan, displayName = "@Alice")
        assertNull(shieldedTipRecipientOf(same, 1L)?.displayName)
    }

    // ── Identity Shielded receipts ───────────────────────────────────────

    @Test
    fun aReceiptIntoTheIdentityAccount_saysSo_andOneIntoAccountZeroDoesNot() {
        val identity = row(
            planShieldedHistoryRowOrSkip(received("03".repeat(32), 3, accountIndex = 1, timestampMs = 1L), CounterpartyOwnership.UNKNOWN, resolve)
        )
        val shielded = row(
            planShieldedHistoryRowOrSkip(received("03".repeat(32), 3, accountIndex = 0, timestampMs = 1L), CounterpartyOwnership.UNKNOWN, resolve)
        )
        assertEquals("res:${R.string.username_pay_source_identity_shielded}", identity.routeLabel)
        assertEquals("res:${R.string.transaction_route_shielded}", shielded.routeLabel)
        // Two rows, never merged: the account is part of the key.
        assertEquals("shielded:1:${"03".repeat(32)}", identity.rowId)
        assertEquals("shielded:0:${"03".repeat(32)}", shielded.rowId)
        assertEquals(TxDisplayCacheEntry.FLAG_SHIELDED_RECEIVED, identity.filterFlags)
    }

    @Test
    fun aMemo_neverHidesThatAReceiptLandedInIdentityShielded_andShowsOnTheSheet() {
        fun withMemo(accountIndex: Int) =
            received("03".repeat(32), 3, accountIndex = accountIndex, timestampMs = 1L).copy(memo = "rent")

        fun rowOf(entry: ShieldedActivityEntry) =
            row(planShieldedHistoryRowOrSkip(entry, CounterpartyOwnership.UNKNOWN, resolve))

        assertEquals("res:${R.string.username_pay_source_identity_shielded}", rowOf(withMemo(1)).routeLabel)
        // A receipt into the ordinary Shielded balance still shows its memo.
        assertEquals("rent", rowOf(withMemo(0)).routeLabel)

        val detail = checkNotNull(platformActivityDetailOf(withMemo(1), CounterpartyOwnership.UNKNOWN))
        assertEquals("rent", platformActivityTypeText(detail, resolve))
        assertEquals(R.string.username_pay_source_identity_shielded, detail.toBalanceRes)
    }

    // ── First-seen dates ─────────────────────────────────────────────────

    private val positions = mapOf(cmxHex(1) to 10L, cmxHex(2) to 20L, cmxHex(3) to 30L)

    @Test
    fun withoutABaseline_noReceiptIsDated_theFirstSyncIsTheWalletsHistory() {
        val plan = planReceiptFirstSeen(
            listOf(received("01".repeat(32), 1), received("02".repeat(32), 3)),
            positions,
            baselinePosition = null,
            storedFirstSeen = emptyMap(),
            nowMs = 1_000L
        )
        assertTrue(plan.datesByRowId.isEmpty())
        assertTrue(plan.toRecord.isEmpty())
    }

    @Test
    fun aReceiptAboveTheBaseline_isDatedNow_andRecorded_oneAtOrBelowItStaysUndated() {
        val old = received("01".repeat(32), 1)
        val atBaseline = received("02".repeat(32), 2)
        val fresh = received("03".repeat(32), 3)
        val plan = planReceiptFirstSeen(listOf(old, atBaseline, fresh), positions, 20L, emptyMap(), 1_000L)

        assertEquals(mapOf("shielded:0:${"03".repeat(32)}" to 1_000L), plan.datesByRowId)
        assertEquals(listOf(ShieldedNoteFirstSeen(cmxHex(3), 1_000L)), plan.toRecord)
    }

    @Test
    fun aRecordedFirstSight_isKept_whateverTheTimeNow_andAcrossAReplacedRow() {
        // The same note under another entry id (platform#6886 replaced the row): same date.
        val replaced = received("0f".repeat(32), 3)
        val plan = planReceiptFirstSeen(listOf(replaced), positions, 20L, mapOf(cmxHex(3) to 500L), 9_999L)
        assertEquals(mapOf("shielded:0:${"0f".repeat(32)}" to 500L), plan.datesByRowId)
        assertTrue(plan.toRecord.isEmpty())
    }

    @Test
    fun aRecordedFirstSight_datesARestoredReceiptToo_butARestoreHasNone() {
        // A restored wallet starts with an empty store and no baseline: undated.
        val plan = planReceiptFirstSeen(listOf(received("03".repeat(32), 3)), positions, null, emptyMap(), 1L)
        assertTrue(plan.datesByRowId.isEmpty())
    }

    @Test
    fun oneRowPerReceipt_eachNoteDatedOnItsOwn_neverGrouped() {
        val a = received("0a".repeat(32), 2)
        val b = received("0b".repeat(32), 3)
        val plan = planReceiptFirstSeen(listOf(a, b), positions, 10L, emptyMap(), 7L)
        assertEquals(
            mapOf("shielded:0:${"0a".repeat(32)}" to 7L, "shielded:0:${"0b".repeat(32)}" to 7L),
            plan.datesByRowId
        )
        assertEquals(2, plan.toRecord.size)
        val rows = planShieldedHistoryRows(
            listOf(a, b),
            { CounterpartyOwnership.UNKNOWN },
            resolve,
            firstSeenMs = { plan.datesByRowId[shieldedHistoryRowId(it.accountIndex, it.id)] }
        ).rows
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.time == 7L })
    }

    @Test
    fun everyNoteOfAReceipt_isRecorded_soARegroupedReceiptKeepsItsFirstSight() {
        // A receipt of notes A and B, first seen at T1.
        val both = entry(
            "0a".repeat(32),
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityDirection.IN,
            noteCmxs = cmx(2) + cmx(3)
        )
        val first = planReceiptFirstSeen(listOf(both), positions, 10L, emptyMap(), 1_000L)
        assertEquals(mapOf("shielded:0:${"0a".repeat(32)}" to 1_000L), first.datesByRowId)
        assertEquals(setOf(cmxHex(2), cmxHex(3)), first.toRecord.map { it.cmxHex }.toSet())
        assertEquals(listOf(cmxHex(2), cmxHex(3)), undatedReceiptCmxs(listOf(both), positions))

        // The SDK regroups it into a receipt of B alone, seen at T2: it keeps T1.
        val onlyB = received("0b".repeat(32), 3)
        val stored = first.toRecord.associate { it.cmxHex to it.firstSeenMs }
        val later = planReceiptFirstSeen(listOf(onlyB), positions, 10L, stored, 9_000L)
        assertEquals(mapOf("shielded:0:${"0b".repeat(32)}" to 1_000L), later.datesByRowId)
        assertTrue(later.toRecord.isEmpty())
    }

    @Test
    fun aReceipt_isDatedByItsEarliestNote() {
        val both = entry(
            "0a".repeat(32),
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityDirection.IN,
            noteCmxs = cmx(2) + cmx(3)
        )
        val plan = planReceiptFirstSeen(listOf(both), positions, 10L, mapOf(cmxHex(3) to 400L), 9_000L)
        assertEquals(mapOf("shielded:0:${"0a".repeat(32)}" to 400L), plan.datesByRowId)
        // The note not seen before is recorded too, at its own first sight.
        assertEquals(listOf(ShieldedNoteFirstSeen(cmxHex(2), 9_000L)), plan.toRecord)
    }

    @Test
    fun aReceiptGroupingAHistoricalNoteWithANewOne_staysUndated_butTheNewNoteIsRecorded() {
        // A: position 10, at the baseline, never seen (the first sync's history). B: position 30, new.
        val mixed = entry(
            "0a".repeat(32),
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityDirection.IN,
            noteCmxs = cmx(1) + cmx(3)
        )
        val plan = planReceiptFirstSeen(listOf(mixed), positions, 10L, emptyMap(), 9_000L)
        assertTrue(plan.datesByRowId.isEmpty())
        assertEquals(listOf(ShieldedNoteFirstSeen(cmxHex(3), 9_000L)), plan.toRecord)

        // B already seen earlier: still undated while A has no evidence.
        val stored = planReceiptFirstSeen(listOf(mixed), positions, 10L, mapOf(cmxHex(3) to 400L), 9_000L)
        assertTrue(stored.datesByRowId.isEmpty())
        assertTrue(stored.toRecord.isEmpty())

        val row = row(
            planShieldedHistoryRowOrSkip(
                mixed,
                CounterpartyOwnership.UNKNOWN,
                resolve,
                firstSeenMs = plan.datesByRowId[shieldedHistoryRowId(mixed.accountIndex, mixed.id)]
            )
        )
        assertTrue(isUnknownDateHistoryRow(row.rowId, row.time))
    }

    @Test
    fun aReceiptWhoseNotesAreAllDated_takesTheEarliest() {
        val both = entry(
            "0a".repeat(32),
            ShieldedActivityKindTag.RECEIVED,
            ShieldedActivityDirection.IN,
            noteCmxs = cmx(1) + cmx(3)
        )
        val plan = planReceiptFirstSeen(
            listOf(both),
            positions,
            10L,
            mapOf(cmxHex(1) to 300L, cmxHex(3) to 400L),
            9_000L
        )
        assertEquals(mapOf("shielded:0:${"0a".repeat(32)}" to 300L), plan.datesByRowId)
        assertTrue(plan.toRecord.isEmpty())
    }

    @Test
    fun datedEntriesAndOtherKinds_areLeftToTheirOwnTime() {
        val dated = received("01".repeat(32), 3, timestampMs = 123L)
        val spend = entry(
            "02".repeat(32),
            ShieldedActivityKindTag.SHIELDED_SPEND,
            ShieldedActivityDirection.OUT,
            noteCmxs = cmx(3)
        )
        val plan = planReceiptFirstSeen(listOf(dated, spend), positions, 0L, emptyMap(), 1L)
        assertTrue(plan.datesByRowId.isEmpty())
    }

    @Test
    fun anUndatedRow_withoutAFirstSight_staysInTheDateUnknownGroup() {
        val row = row(planShieldedHistoryRowOrSkip(received("01".repeat(32), 1), CounterpartyOwnership.UNKNOWN, resolve))
        assertTrue(isUnknownDateHistoryRow(row.rowId, row.time))
        val dated = row(
            planShieldedHistoryRowOrSkip(received("01".repeat(32), 1), CounterpartyOwnership.UNKNOWN, resolve, firstSeenMs = 77L)
        )
        assertEquals(77L, dated.time)
    }

    @Test
    fun theBaseline_isTheHighestNotePosition_orMinusOneWithoutNotes() {
        assertEquals(30L, maxNotePositionOf(positions))
        assertEquals(-1L, maxNotePositionOf(emptyMap()))
    }

    @Test
    fun theDetailSheet_takesTheRowsFirstSeenDate_onlyWhenTheEntryIsUndated() {
        val undated = PlatformActivityDetail(
            titleRes = 1, iconType = 0, principalDuffs = 1, outgoing = false, signless = false, feeDuffs = null,
            timestampMs = 0L, statusRes = 1, memo = null, routeRes = null, fromBalanceRes = null, toBalanceRes = null
        )
        assertEquals(500L, undated.datedBy(500L).timestampMs)
        assertEquals(0L, undated.datedBy(-5L).timestampMs)
        assertEquals(0L, undated.datedBy(null).timestampMs)
        assertEquals(9L, undated.copy(timestampMs = 9L).datedBy(500L).timestampMs)
    }
}
