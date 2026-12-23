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

import android.app.Application
import de.schildbach.wallet.service.platform.sdk.SdkUsernameQueries
import de.schildbach.wallet.service.platform.sdk.SdkVotingQueries
import de.schildbach.wallet.service.platform.sdk.VoteContender
import de.schildbach.wallet.service.platform.sdk.VoteContenders
import de.schildbach.wallet.service.platform.sdk.identityOwnsOrContendsFor
import de.schildbach.wallet.ui.dashpay.testPlatformRepo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.dashj.platform.dpp.identifier.Identifier
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Optional

/**
 * A contested name's vote state has no legacy route, so a read the Kotlin SDK could not answer has
 * to stay "unknown" where the wallet decides something from it. The recovery walks and the check
 * before a registration decide whether an identity is a contender for a name: taking an unreadable
 * or partial vote state for "not a contender" there would send the owner of a paid, pending request
 * to pick another name, or pay for it again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class VoteStateUnavailableTest {
    private val ownId = Identifier.from(ByteArray(32) { 7 })
    private val queries = mockk<SdkVotingQueries>()

    @Test
    fun `a recovery read that is unknown or incomplete throws instead of reading as no contenders`() {
        coEvery { queries.recoveryContenders("alice") } throws
            IllegalStateException("Vote state unavailable or incomplete")
        val repo = testPlatformRepo(sdkVotingQueries = queries)

        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo.recoveryContenders("alice") }
        }
    }

    @Test
    fun `a recovery read is the complete read, and never the one that may hold a partial page`() = runBlocking {
        val contested = VoteContenders(
            Optional.empty(),
            mapOf(ownId to VoteContender(ownId, votes = 1, label = "alice", createdAt = 1_000L)),
            0,
            0
        )
        coEvery { queries.recoveryContenders("alice") } returns contested
        val repo = testPlatformRepo(sdkVotingQueries = queries)

        assertSame(contested, repo.recoveryContenders("alice"))
        verify(exactly = 0) { queries.getVoteContendersOrNull(any()) }
    }

    @Test
    fun `the check before a registration reads the complete vote state and fails closed`() {
        val usernames = mockk<SdkUsernameQueries> {
            coEvery { getDomainDocumentsByOwnerOrNull(ownId.toString()) } returns emptyList()
        }
        val repo = testPlatformRepo(sdkUsernameQueries = usernames, sdkVotingQueries = queries)

        // A contestable label the identity already contends for.
        coEvery { queries.recoveryContenders("alice") } returns VoteContenders(
            Optional.empty(),
            mapOf(ownId to VoteContender(ownId, votes = 0, label = "alice", createdAt = 1_000L)),
            0,
            0
        )
        assertTrue(runBlocking { identityOwnsOrContendsFor(repo, ownId.toString(), "alice") })

        // Unknown or incomplete: not "does not contend", which would let it pay for the name again.
        coEvery { queries.recoveryContenders("alice") } throws
            IllegalStateException("Vote state unavailable or incomplete")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { identityOwnsOrContendsFor(repo, ownId.toString(), "alice") }
        }
        verify(exactly = 0) { queries.getVoteContendersOrNull(any()) }
    }

    @Test
    fun `only the display read turns an unreadable vote state into no contenders`() {
        every { queries.getVoteContendersOrNull("alice") } returns null
        val repo = testPlatformRepo(sdkVotingQueries = queries)

        assertTrue(repo.getVoteContenders("alice").isEmpty())
        assertThrows(IllegalStateException::class.java) { repo.getVoteContendersOrThrow("alice") }
    }
}
