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

package de.schildbach.wallet.ui.more.connections.sign

import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.ParsedBatchedTransition
import org.dashfoundation.dashsdk.identity.ParsedDataContract
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

class SignSummaryTest {
    private val id1 = ByteArray(32) { 1 }
    private val id2 = ByteArray(32) { 2 }
    private val id3 = ByteArray(32) { 3 }

    private fun credits(dash: Long) = BigInteger.valueOf(dash * 100_000_000_000)

    private fun document(action: String, amount: ULong? = null, complete: Boolean = true, details: String? = null) =
        ParsedBatchedTransition.Document(id1, "note", id2, action, amount, id3, complete, details)

    @Test
    fun `a transfer names the exact amount and recipient`() {
        val summary = describe(transfer(amount = 123_456_789uL))
        val effect = summary.effects.single() as SignEffect.CreditTransfer
        assertEquals(BigInteger.valueOf(123_456_789), effect.credits)
        assertEquals(Base58.encode(id2), effect.recipientId)
        assertTrue(summary.decodedFields.isEmpty())
        assertEquals(0, summary.feeIncreasePercent)
    }

    @Test
    fun `an amount above the signed range is not negative`() {
        val effect = describe(transfer(amount = ULong.MAX_VALUE)).effects.single() as SignEffect.CreditTransfer
        assertEquals(BigInteger("18446744073709551615"), effect.credits)
    }

    @Test
    fun `an identity update lists every key with its bounds and limits`() {
        fun key(id: Int, level: SecurityLevel, bounds: ContractBounds?) = IdentityPubkey(
            id, KeyType.ECDSA_SECP256K1, KeyPurpose.AUTHENTICATION, level, ByteArray(33), false, bounds,
            totalBudget = 100_000_000_000L, expiresAt = 5L
        )
        val update = ParsedStateTransitionKind.IdentityUpdate(
            id1,
            listOf(
                key(4, SecurityLevel.MASTER, null),
                key(5, SecurityLevel.HIGH, ContractBounds.SingleContract(id2)),
                key(6, SecurityLevel.HIGH, ContractBounds.SingleContractDocumentType(id2, "no\u202ete")),
                key(7, SecurityLevel.HIGH, ContractBounds.ContractGroup(id3))
            ),
            listOf(1, 2)
        )
        assertThrows(IncompleteDescriptionException::class.java) {
            describe(parsed(update), listOf(key(1, SecurityLevel.HIGH, null)))
        }
        val summary = describe(
            parsed(update),
            listOf(key(2, SecurityLevel.MASTER, null), key(1, SecurityLevel.HIGH, ContractBounds.SingleContract(id2)))
        )
        assertTrue(summary.changesMasterKey)
        assertTrue(summary.risks.containsAll(listOf(SignRisk.ADDS_MASTER_KEY, SignRisk.DISABLES_MASTER_KEY)))
        val added = summary.effects.filterIsInstance<SignEffect.KeyAdded>().map { it.key }
        assertEquals(listOf(4, 5, 6, 7), added.map { it.id })
        assertEquals(
            listOf(
                null,
                KeyBounds.Contract(Base58.encode(id2)),
                KeyBounds.DocumentType(Base58.encode(id2), "no\\u{202e}te"),
                KeyBounds.Group(Base58.encode(id3))
            ),
            added.map { it.bounds }
        )
        assertEquals(BigInteger.valueOf(100_000_000_000), added.first().budgetCredits)
        assertEquals("00".repeat(33), added.first().data)
        assertEquals(5L, added.first().expiresAt)
        val disabled = summary.effects.filterIsInstance<SignEffect.KeyDisabled>().map { it.key }
        assertEquals(listOf(1, 2), disabled.map { it.id })
        assertEquals(KeyBounds.Contract(Base58.encode(id2)), disabled.first().bounds)
        assertEquals(SecurityLevel.MASTER, disabled.last().securityLevel)
        assertFalse(describe(transfer()).changesMasterKey)
    }

    @Test
    fun `a large dump is split without losing or breaking a character`() {
        val dump = "a".repeat(1_999) + "\uD83D\uDE00" + "b".repeat(5_000)
        val pieces = inPieces(dump)
        assertEquals(dump, pieces.joinToString(""))
        assertTrue(pieces.size > 3 && pieces.none { it.length > 2_000 || it.last().isHighSurrogate() })
        assertEquals(listOf("short"), inPieces("short"))
    }

    @Test
    fun `approving needs the end of the request on the screen`() {
        assertFalse(isRequestSeen(lastEnd = null, viewportEnd = 900))
        assertFalse(isRequestSeen(lastEnd = 901, viewportEnd = 900))
        assertTrue(isRequestSeen(lastEnd = 900, viewportEnd = 900))
    }

    @Test
    fun `every row of a batch is listed, with token amounts told apart from prices`() {
        val token = { action: String, amount: ULong, count: ULong? ->
            ParsedBatchedTransition.Token(id1, id2, 0, action, amount, null, count, true, null)
        }
        val batch = ParsedStateTransitionKind.Batch(
            id1,
            listOf(
                document("Purchase", amount = 200_000_000_000uL),
                token("Transfer", 7uL, null),
                token("DirectPurchase", 300_000_000_000uL, 9uL)
            )
        )
        val effects = describe(parsed(batch)).effects
        assertEquals(credits(2), (effects[0] as SignEffect.Document).credits)
        assertEquals("7" to null, (effects[1] as SignEffect.Token).let { it.units to it.credits })
        assertEquals("9" to credits(3), (effects[2] as SignEffect.Token).let { it.units to it.credits })
    }

    @Test
    fun `fields the summary leaves out are shown in full and made safe`() {
        val row = document("Create", complete = false, details = "a\n\u202eb\u0000")
        val batch = ParsedStateTransitionKind.Batch(id1, listOf(row))
        assertEquals(listOf("a\n\\u{202e}b\\u{0}"), describe(parsed(batch, complete = false)).decodedFields)
        val other = describe(parsed(ParsedStateTransitionKind.Other, false, "all of it", kindName = "MasternodeVote"))
        assertEquals(listOf(SignEffect.Other("MasternodeVote")), other.effects)
        assertEquals(listOf("all of it"), other.decodedFields)
    }

    @Test
    fun `the ids a request names are listed once each`() {
        val batch = ParsedStateTransitionKind.Batch(id1, listOf(document("Transfer"), document("Transfer")))
        val summary = describe(parsed(batch, kindName = "DocumentsBatch([Transfer, Transfer])"))
        assertEquals(listOf(Base58.encode(id1)), summary.contractIds)
        assertEquals(listOf(Base58.encode(id3)), summary.recipientIds)
        assertEquals("Batch", summary.kindName)
        assertEquals("Unknown", describe(parsed(transfer().kind, kindName = "Kind of 5")).kindName)
    }

    @Test
    fun `what cannot be shown in full is not offered for approval`() {
        val rows = listOf(document("Create"), document("Create", complete = false))
        val batch = ParsedStateTransitionKind.Batch(id1, rows)
        listOf(
            parsed(batch, complete = false, details = "only the first"),
            transfer(complete = false),
            transfer(complete = false, details = "  "),
            parsed(ParsedStateTransitionKind.Batch(id1, emptyList()))
        ).forEach { assertThrows(IncompleteDescriptionException::class.java) { describe(it) } }
    }

    @Test
    fun `contracts name their document types and the fee increase is kept`() {
        val contract = ParsedDataContract(id2, id1, listOf("note", "bad\u200btype"))
        val summary = describe(parsed(ParsedStateTransitionKind.DataContractCreate(contract), feeIncrease = 25))
        assertEquals(
            SignEffect.Contract(true, Base58.encode(id2), listOf("note", "bad\\u{200b}type")),
            summary.effects.single()
        )
        assertEquals(25, summary.feeIncreasePercent)
    }

    @Test
    fun `control, direction, invisible and unpaired characters are written out`() {
        assertEquals(
            "a\\u{a}b\\u{9}\\u{202e}\\u{2066}\\u{200d}\\u{2028}\\u{d800}",
            safeText("a\nb\t\u202e\u2066\u200d\u2028\ud800")
        )
        assertEquals("Zoë 日本 😀", safeText("Zoë 日本 😀"))
    }
}
