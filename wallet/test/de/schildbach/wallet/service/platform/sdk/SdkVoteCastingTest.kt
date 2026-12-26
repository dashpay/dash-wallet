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

import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.Sha256Hash
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test

/**
 * Host-JVM tests for [UsernameVoteChoice] and [SdkVoteCasting]. No native calls: the SDK's vote
 * call is faked through [SdkVoteCastingSource].
 */
class SdkVoteCastingTest {

    private val contender = Identifier.from(ByteArray(32) { 7 }).toString()
    private val dpnsContract = Identifier.from(ByteArray(32) { 3 })
    private val votingKey = ByteArray(32) { 9 }

    /** 00 01 02 … 1f, so its reversal is unmistakable. */
    private val proTxHash = Sha256Hash.wrap(ByteArray(32) { it.toByte() })

    // ── The text form the vote work carries ──────────────────────────────

    @Test
    fun aChoice_encodesToTheTextTheLegacyTypeWrote() {
        // Pinned literally: work queued by an earlier build carries exactly these strings
        // (the legacy `ResourceVoteChoice.toString()`: its tag name, and "tag:id" for a contender).
        assertEquals("TowardsIdentity:$contender", UsernameVoteChoice.TowardsIdentity(contender).encode())
        assertEquals("Abstain", UsernameVoteChoice.Abstain.encode())
        assertEquals("Lock", UsernameVoteChoice.Lock.encode())
    }

    @Test
    fun aChoice_decodesBackFromItsText() {
        val choices = listOf(
            UsernameVoteChoice.TowardsIdentity(contender),
            UsernameVoteChoice.Abstain,
            UsernameVoteChoice.Lock
        )
        for (choice in choices) {
            assertEquals(choice, UsernameVoteChoice.decode(choice.encode()))
        }
    }

    @Test
    fun textThatIsNotAChoice_isRejected_neverGuessed() {
        val invalid = listOf(
            "",
            "Approve",
            "lock", // the tags are case-sensitive
            "abstain",
            "TowardsIdentity", // no contender
            "TowardsIdentity:", // an empty contender
            "TowardsIdentity:not-base58!",
            "TowardsIdentity:abc", // base58, but not a 32-byte id
            "TowardsIdentity:$contender:extra",
            "Abstain:$contender",
            "Lock:x"
        )
        for (text in invalid) {
            try {
                UsernameVoteChoice.decode(text)
                fail("'$text' decoded as a vote choice")
            } catch (expected: IllegalArgumentException) {
                // a vote is never cast on a guess
            }
        }
    }

    // ── The call into the SDK ────────────────────────────────────────────

    private class FakeSource(var onCast: () -> Unit = {}) : SdkVoteCastingSource {
        var calls = 0
        var contractId: String? = null
        var indexLabel: String? = null
        var choice: UsernameVoteChoice? = null
        var proTxHashWireOrder: ByteArray? = null
        var votingPrivateKey: ByteArray? = null
        var starts = 0

        override suspend fun ensureStarted() {
            starts++
        }

        override suspend fun castVote(
            contractId: String,
            indexLabel: String,
            choice: UsernameVoteChoice,
            proTxHashWireOrder: ByteArray,
            votingPrivateKey: ByteArray
        ) {
            calls++
            this.contractId = contractId
            this.indexLabel = indexLabel
            this.choice = choice
            this.proTxHashWireOrder = proTxHashWireOrder
            this.votingPrivateKey = votingPrivateKey
            onCast()
        }
    }

    private fun casting(source: FakeSource, contract: Identifier? = dpnsContract) =
        SdkVoteCasting(source) { contract }

    @Test
    fun startingTheSdk_isAskedOfTheSource_andCastsNothing() = runBlocking {
        val source = FakeSource()

        casting(source).ensureSdkStarted()

        assertEquals(1, source.starts)
        assertEquals(0, source.calls)
    }

    @Test
    fun aVote_goesToTheDpnsContest_withTheChoiceAndTheKey() = runBlocking {
        val source = FakeSource()
        val choice = UsernameVoteChoice.TowardsIdentity(contender)

        casting(source).castVote("a11ce", choice, proTxHash, votingKey)

        assertEquals(1, source.calls)
        assertEquals(dpnsContract.toString(), source.contractId)
        assertEquals("a11ce", source.indexLabel)
        assertEquals(choice, source.choice)
        assertArrayEquals(votingKey, source.votingPrivateKey)
    }

    @Test
    fun theProTxHash_isPassedInWireOrder_theReverseOfWhatTheWalletHolds() = runBlocking {
        // The wallet's hash is the one an explorer shows. The SDK takes the reverse and turns it
        // back itself; passed as held, Platform looks for a voter identity that does not exist
        // and rejects every vote.
        val source = FakeSource()

        casting(source).castVote("a11ce", UsernameVoteChoice.Lock, proTxHash, votingKey)

        assertArrayEquals(ByteArray(32) { (31 - it).toByte() }, source.proTxHashWireOrder)
        assertEquals(0x1f.toByte(), source.proTxHashWireOrder?.first())
    }

    @Test
    fun aLabelThatStartsWith0x_isEscaped_soItStaysText() = runBlocking {
        // "oxford" normalizes to "0xf0rd". Unescaped, the FFI would read it as hex bytes and the
        // vote would go to another poll or fail as invalid hex.
        val source = FakeSource()

        casting(source).castVote("0xf0rd", UsernameVoteChoice.Abstain, proTxHash, votingKey)

        assertEquals("\\0xf0rd", source.indexLabel)
    }

    @Test
    fun aKeyOfTheWrongSize_isRefusedBeforeAnythingIsSent() {
        val source = FakeSource()

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { casting(source).castVote("a11ce", UsernameVoteChoice.Lock, proTxHash, ByteArray(33)) }
        }
        assertEquals(0, source.calls)
    }

    @Test
    fun withoutTheDpnsContractId_nothingIsSent() {
        val source = FakeSource()

        assertThrows(IllegalStateException::class.java) {
            runBlocking { casting(source, contract = null).castVote("a11ce", UsernameVoteChoice.Lock, proTxHash, votingKey) }
        }
        assertEquals(0, source.calls)
    }

    @Test
    fun aRejectedVote_isThrownAsTheSdkReportedIt() {
        // The worker classifies the failure by its message, so it must arrive untouched.
        val rejection = IllegalStateException("Protocol error: Masternode vote is already present")
        val source = FakeSource(onCast = { throw rejection })

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking { casting(source).castVote("a11ce", UsernameVoteChoice.Lock, proTxHash, votingKey) }
        }
        assertSame(rejection, thrown)
        assertEquals(1, source.calls)
    }
}
