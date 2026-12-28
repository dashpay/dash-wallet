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

package de.schildbach.wallet.service.platform

import de.schildbach.wallet.service.DashSystemService
import de.schildbach.wallet.service.platform.sdk.CastVoteResult
import de.schildbach.wallet.service.platform.sdk.SdkMasternodeQueries
import de.schildbach.wallet.service.platform.sdk.SdkVoteCasting
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.Sha256Hash
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlatformDocumentBroadcastService.broadcastUsernameVotes] casts votes through the Kotlin SDK
 * only. The legacy client ([PlatformService], [PlatformRepo]) is a strict mock, so any call into
 * it (the voter-identity fetch, the legacy vote broadcast) fails the test.
 */
class BroadcastUsernameVotesTest {

    private val masternodeKey = ECKey()
    private val keyBytes: ByteArray = masternodeKey.privKeyBytes
    private val firstMasternode = Sha256Hash.wrap(ByteArray(32) { 1 })
    private val secondMasternode = Sha256Hash.wrap(ByteArray(32) { 2 })
    private val towardsAlice = UsernameVoteChoice.TowardsIdentity(Identifier.from(ByteArray(32) { 7 }).toString())

    private val legacyClient = mockk<PlatformService>()
    private val legacyRepo = mockk<PlatformRepo>()
    private val dashSystemService = mockk<DashSystemService> {
        // dashj sync is held after the cutover: its masternode list cannot answer.
        every { system } throws IllegalStateException("dashj sync is held")
    }
    private val masternodes = mockk<SdkMasternodeQueries>()
    private val voteCasting = mockk<SdkVoteCasting> {
        coEvery { ensureSdkStarted() } returns Unit
    }

    private fun service() = PlatformDocumentBroadcastService(
        dashSystemService = dashSystemService,
        platform = legacyClient,
        identityRepository = mockk(),
        platformRepo = legacyRepo,
        analytics = mockk(relaxed = true),
        walletDataProvider = mockk(),
        platformSyncService = mockk(),
        sdkDashPayWrites = mockk(),
        sdkIdentityVerifyWrites = mockk(),
        sdkWalletBinder = mockk(),
        sdkMasternodeQueries = masternodes,
        sdkVoteCasting = voteCasting,
        sdkProfileQueries = mockk(),
        sdkContactRequestQueries = mockk()
    )

    private fun masternodesOfTheKey(vararg proTxHashes: Sha256Hash) {
        every { masternodes.proTxHashesByVotingKey(match { it.contentEquals(masternodeKey.pubKeyHash) }) } returns
            proTxHashes.toList()
    }

    private fun everyVoteIsAccepted() {
        coEvery { voteCasting.castVote(any(), any(), any(), any()) } returns Unit
    }

    @Test
    fun oneVoteIsCast_perMasternodeAndName_inOrder() = runBlocking {
        masternodesOfTheKey(firstMasternode, secondMasternode)
        everyVoteIsAccepted()

        val results = service().broadcastUsernameVotes(
            listOf("a11ce", "b0b"),
            listOf(towardsAlice, UsernameVoteChoice.Lock),
            listOf(keyBytes)
        )

        assertEquals(
            listOf(
                CastVoteResult("a11ce", towardsAlice, null),
                CastVoteResult("b0b", UsernameVoteChoice.Lock, null),
                CastVoteResult("a11ce", towardsAlice, null),
                CastVoteResult("b0b", UsernameVoteChoice.Lock, null)
            ),
            results
        )
        coVerifyOrder {
            voteCasting.castVote("a11ce", towardsAlice, firstMasternode, match { it.contentEquals(keyBytes) })
            voteCasting.castVote("b0b", UsernameVoteChoice.Lock, firstMasternode, match { it.contentEquals(keyBytes) })
            voteCasting.castVote("a11ce", towardsAlice, secondMasternode, match { it.contentEquals(keyBytes) })
            voteCasting.castVote("b0b", UsernameVoteChoice.Lock, secondMasternode, match { it.contentEquals(keyBytes) })
        }
    }

    @Test
    fun aKeyGivenOncePerMasternode_castsEachVoteOnce() = runBlocking {
        // The caller stores one entry per masternode, so a key that controls two arrives twice.
        masternodesOfTheKey(firstMasternode, secondMasternode)
        everyVoteIsAccepted()

        val results = service().broadcastUsernameVotes(
            listOf("a11ce"),
            listOf(towardsAlice),
            listOf(keyBytes, keyBytes.copyOf())
        )

        assertEquals(2, results.size)
        coVerify(exactly = 1) { voteCasting.castVote("a11ce", towardsAlice, firstMasternode, any()) }
        coVerify(exactly = 1) { voteCasting.castVote("a11ce", towardsAlice, secondMasternode, any()) }
    }

    @Test
    fun twoDifferentKeys_eachCastForTheirOwnMasternode() = runBlocking {
        val otherKey = ECKey()
        masternodesOfTheKey(firstMasternode)
        every { masternodes.proTxHashesByVotingKey(match { it.contentEquals(otherKey.pubKeyHash) }) } returns
            listOf(secondMasternode)
        everyVoteIsAccepted()

        val results = service().broadcastUsernameVotes(
            listOf("a11ce"),
            listOf(towardsAlice),
            listOf(keyBytes, otherKey.privKeyBytes)
        )

        assertEquals(2, results.size)
        coVerify(exactly = 1) {
            voteCasting.castVote("a11ce", towardsAlice, firstMasternode, match { it.contentEquals(keyBytes) })
        }
        coVerify(exactly = 1) {
            voteCasting.castVote("a11ce", towardsAlice, secondMasternode, match { it.contentEquals(otherKey.privKeyBytes) })
        }
    }

    @Test
    fun aRejectedVote_isInItsResult_andTheRestAreStillCast() = runBlocking {
        masternodesOfTheKey(firstMasternode)
        val rejection = IllegalStateException("Masternode vote is already present")
        coEvery { voteCasting.castVote("a11ce", any(), any(), any()) } throws rejection
        coEvery { voteCasting.castVote("b0b", any(), any(), any()) } returns Unit

        val results = service().broadcastUsernameVotes(
            listOf("a11ce", "b0b"),
            listOf(UsernameVoteChoice.Abstain, UsernameVoteChoice.Abstain),
            listOf(keyBytes)
        )

        assertEquals(2, results.size)
        assertEquals("a11ce", results[0].normalizedLabel)
        assertSame("the worker classifies the failure by its message", rejection, results[0].error)
        assertTrue(results[1].accepted)
        assertNull(results[1].error)
    }

    @Test
    fun aMasternodeWithoutAVoterIdentity_isAFailedVote_notASkippedMasternode() = runBlocking {
        // The SDK derives the voter identity itself. The legacy path fetched it first and, when
        // that failed, dropped the masternode without a word in the result.
        masternodesOfTheKey(firstMasternode, secondMasternode)
        coEvery { voteCasting.castVote(any(), any(), firstMasternode, any()) } throws
            IllegalStateException("voter identity not found")
        coEvery { voteCasting.castVote(any(), any(), secondMasternode, any()) } returns Unit

        val results = service().broadcastUsernameVotes(listOf("a11ce"), listOf(UsernameVoteChoice.Lock), listOf(keyBytes))

        assertEquals(listOf(false, true), results.map { it.accepted })
    }

    @Test
    fun aKeyThatControlsNoMasternode_castsNothing() = runBlocking {
        masternodesOfTheKey()

        val results = service().broadcastUsernameVotes(listOf("a11ce"), listOf(UsernameVoteChoice.Lock), listOf(keyBytes))

        assertTrue(results.isEmpty())
        coVerify(exactly = 0) { voteCasting.castVote(any(), any(), any(), any()) }
    }

    @Test
    fun theSdkIsStarted_beforeTheMasternodesOfTheKeyAreLookedUp() = runBlocking {
        // The lookup answers "none" while the SDK is down. Vote work that resumes in a fresh
        // process must not read that as a key that controls no masternode.
        masternodesOfTheKey(firstMasternode)
        everyVoteIsAccepted()

        service().broadcastUsernameVotes(listOf("a11ce"), listOf(UsernameVoteChoice.Lock), listOf(keyBytes))

        coVerifyOrder {
            voteCasting.ensureSdkStarted()
            masternodes.proTxHashesByVotingKey(any())
            voteCasting.castVote(any(), any(), any(), any())
        }
    }

    @Test
    fun anSdkThatCannotStart_isThrown_notReportedAsNoMasternode() {
        val failure = IllegalStateException("SDK bootstrap failed")
        coEvery { voteCasting.ensureSdkStarted() } throws failure

        val thrown = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                service().broadcastUsernameVotes(listOf("a11ce"), listOf(UsernameVoteChoice.Lock), listOf(keyBytes))
            }
        }

        assertSame(failure, thrown)
        verify(exactly = 0) { masternodes.proTxHashesByVotingKey(any()) }
        coVerify(exactly = 0) { voteCasting.castVote(any(), any(), any(), any()) }
    }

    @Test
    fun cancellation_isRethrown_notRecordedAsARejectedVote() {
        masternodesOfTheKey(firstMasternode)
        coEvery { voteCasting.castVote(any(), any(), any(), any()) } throws CancellationException("work stopped")

        assertThrows(CancellationException::class.java) {
            runBlocking {
                service().broadcastUsernameVotes(listOf("a11ce"), listOf(UsernameVoteChoice.Lock), listOf(keyBytes))
            }
        }
    }

    @Test
    fun namesAndChoices_mustPairUp() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                service().broadcastUsernameVotes(listOf("a11ce", "b0b"), listOf(UsernameVoteChoice.Lock), listOf(keyBytes))
            }
        }
    }
}
