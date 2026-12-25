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

package de.schildbach.wallet.ui.dashpay.work

import de.schildbach.wallet.database.entity.UsernameVote
import de.schildbach.wallet.service.platform.sdk.CastVoteResult
import de.schildbach.wallet.service.platform.sdk.UsernameVoteChoice
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `username_votes` row written for an accepted vote ([usernameVoteOf]). The columns must
 * read as the rows written before the wallet owned the vote types: the vote counts and the
 * "already voted" checks read them back.
 */
class UsernameVoteRecordTest {

    private val contender = "5DbLwAxGBzUzo81VewMUwn4b5P4bpv9FNFybi25XB5Bk"

    private fun recordOf(choice: UsernameVoteChoice) = usernameVoteOf(CastVoteResult("a11ce", choice, null))

    @Test
    fun aVoteForAContender_recordsTheContender_asAnApproval() {
        val vote = recordOf(UsernameVoteChoice.TowardsIdentity(contender))

        assertEquals("a11ce", vote.username)
        assertEquals(contender, vote.identity)
        assertEquals(UsernameVote.APPROVE, vote.type)
    }

    @Test
    fun anAbstainAndALock_nameNoContender_asTheOlderRowsDo() {
        val abstain = recordOf(UsernameVoteChoice.Abstain)
        val lock = recordOf(UsernameVoteChoice.Lock)

        assertEquals(UsernameVote.ABSTAIN, abstain.type)
        assertEquals(UsernameVote.LOCK, lock.type)
        // the text "null", not an empty string: what the legacy code stored for these
        assertEquals("null", abstain.identity)
        assertEquals("null", lock.identity)
    }
}
