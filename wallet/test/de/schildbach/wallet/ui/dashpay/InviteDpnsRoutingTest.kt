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

package de.schildbach.wallet.ui.dashpay

import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.ui.username.UsernameType
import org.dashj.platform.dashpay.UsernameStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the SDK invite-DPNS routing decisions in
 * [de.schildbach.wallet.ui.dashpay.CreateIdentityService.registerUsername],
 * pinned to the RESUMED-record shapes observed live on the S22 (11.10.50):
 * an SDK-claimed shielded invite with a contested primary + instant
 * secondary whose record resumed at PREORDER_SECONDARY_REGISTERING, took
 * the legacy dashj preorder path on the SECONDARY branch ("signer callback
 * returned 0"), and then crashed the next resume on an uninitialized
 * wrapper uniqueId. The routing must engage for EVERY username type, skip
 * only what is already registered, and resolve the identity id from
 * persisted state when the in-flight claim value is gone.
 */
class InviteDpnsRoutingTest {

    private val onChainId = "FhB6GWvVvrgB4Th4rCKQPUPCeeVsEXCwwqSqNYfXecEq"

    // ── State quartets: the mapping the state machine marches through ────

    @Test
    fun usernameRegistrationStates_mapPerType() {
        val primary = usernameRegistrationStates(UsernameType.Primary)
        assertEquals(IdentityCreationState.PREORDER_REGISTERING, primary.preorderRegistering)
        assertEquals(IdentityCreationState.PREORDER_REGISTERED, primary.preorderRegistered)
        assertEquals(IdentityCreationState.USERNAME_REGISTERING, primary.domainRegistering)
        assertEquals(IdentityCreationState.USERNAME_REGISTERED, primary.domainRegistered)

        val secondary = usernameRegistrationStates(UsernameType.Secondary)
        assertEquals(IdentityCreationState.PREORDER_SECONDARY_REGISTERING, secondary.preorderRegistering)
        assertEquals(IdentityCreationState.PREORDER_SECONDARY_REGISTERED, secondary.preorderRegistered)
        assertEquals(IdentityCreationState.USERNAME_SECONDARY_REGISTERING, secondary.domainRegistering)
        assertEquals(IdentityCreationState.USERNAME_SECONDARY_REGISTERED, secondary.domainRegistered)
    }

    /**
     * The dual-name state machine runs the SECONDARY (instant) stages before
     * the PRIMARY stages — the per-name skip rule depends on this ordering,
     * so pin it against enum reordering.
     */
    @Test
    fun secondaryStages_orderedBeforePrimaryStages() {
        assertTrue(
            IdentityCreationState.USERNAME_SECONDARY_REGISTERED <
                IdentityCreationState.PREORDER_REGISTERING
        )
        assertTrue(
            IdentityCreationState.IDENTITY_REGISTERED <
                IdentityCreationState.PREORDER_SECONDARY_REGISTERING
        )
    }

    // ── Resumed-record shapes ────────────────────────────────────────────

    /**
     * THE S22 RECORD: resumed at PREORDER_SECONDARY_REGISTERING (with a
     * stamped error) — BOTH names still pending. The secondary must
     * register (this is the branch the primary-only scoping sent into the
     * legacy dashj signer), and the primary after it.
     */
    @Test
    fun resumedRecord_bothPending_registersBoth() {
        val state = IdentityCreationState.PREORDER_SECONDARY_REGISTERING
        assertTrue(sdkInviteDpnsShouldRegister(state, UsernameType.Secondary))
        assertTrue(sdkInviteDpnsShouldRegister(state, UsernameType.Primary))
    }

    /** Fresh claim: identity just registered, nothing preordered yet. */
    @Test
    fun freshClaim_identityRegistered_registersBoth() {
        val state = IdentityCreationState.IDENTITY_REGISTERED
        assertTrue(sdkInviteDpnsShouldRegister(state, UsernameType.Secondary))
        assertTrue(sdkInviteDpnsShouldRegister(state, UsernameType.Primary))
    }

    /**
     * Secondary landed, primary pending: every primary-stage resume state
     * must SKIP the secondary (no re-register, no state regression) and
     * still register the primary.
     */
    @Test
    fun resumedRecord_primaryPending_skipsSecondary_registersPrimary() {
        for (state in listOf(
            IdentityCreationState.USERNAME_SECONDARY_REGISTERED,
            IdentityCreationState.PREORDER_REGISTERING,
            IdentityCreationState.PREORDER_REGISTERED,
            IdentityCreationState.USERNAME_REGISTERING
        )) {
            assertFalse(
                "secondary must be skipped at $state",
                sdkInviteDpnsShouldRegister(state, UsernameType.Secondary)
            )
            assertTrue(
                "primary must register at $state",
                sdkInviteDpnsShouldRegister(state, UsernameType.Primary)
            )
        }
    }

    /**
     * Secondary pending mid-stage: a crash between the secondary's
     * registering and registered stamps resumes INSIDE the secondary
     * stages — it must re-register the secondary (idempotent retry), and
     * the primary stays due after it.
     */
    @Test
    fun resumedRecord_secondaryPendingMidStage_reRegistersSecondary() {
        for (state in listOf(
            IdentityCreationState.PREORDER_SECONDARY_REGISTERING,
            IdentityCreationState.PREORDER_SECONDARY_REGISTERED,
            IdentityCreationState.USERNAME_SECONDARY_REGISTERING
        )) {
            assertTrue(
                "secondary must register at $state",
                sdkInviteDpnsShouldRegister(state, UsernameType.Secondary)
            )
        }
    }

    /** Both registered (and every later stage): nothing re-registers. */
    @Test
    fun resumedRecord_bothRegistered_skipsBoth() {
        for (state in listOf(
            IdentityCreationState.USERNAME_REGISTERED,
            IdentityCreationState.DASHPAY_PROFILE_CREATING,
            IdentityCreationState.REQUESTED_NAME_CHECKED,
            IdentityCreationState.VOTING,
            IdentityCreationState.DONE
        )) {
            assertFalse(sdkInviteDpnsShouldRegister(state, UsernameType.Secondary))
            assertFalse(sdkInviteDpnsShouldRegister(state, UsernameType.Primary))
        }
    }

    // ── Identity-id resolution on resume ─────────────────────────────────

    @Test
    fun identityId_inFlightClaimWins_whenPresent() {
        assertEquals(
            "inflight",
            resolveSdkInviteIdentityId("inflight", onChainId, "wrapper")
        )
    }

    /**
     * THE RESUME CASE: after an interruption the in-flight claim id is gone
     * (it is process-local) — the persisted record's identityId is
     * authoritative, and no wrapper state is needed at all.
     */
    @Test
    fun identityId_persistedRecordWins_onResume() {
        assertEquals(onChainId, resolveSdkInviteIdentityId(null, onChainId, null))
        assertEquals(onChainId, resolveSdkInviteIdentityId(null, onChainId, "wrapper"))
    }

    @Test
    fun identityId_wrapperIsLastResort_andNullNeverCrashes() {
        assertEquals("wrapper", resolveSdkInviteIdentityId(null, null, "wrapper"))
        // All sources empty → null: the caller fails retryably, never with
        // an UninitializedPropertyAccessException.
        assertNull(resolveSdkInviteIdentityId(null, null, null))
    }

    // ── In-process stage advance: the record's names are inviolable ──────

    private fun dualRecord(
        state: IdentityCreationState = IdentityCreationState.PREORDER_SECONDARY_REGISTERING,
        primary: String? = "fhjf",
        secondary: String? = "fhjf-2"
    ) = BlockchainIdentityData(
        state, null, primary, secondary, onChainId, false, usingInvite = true
    )

    /**
     * THE 11.10.51 IN-PROCESS DEFECT, pinned: the secondary pass's success
     * bookkeeping must not touch the record's primary (the old path adopted
     * the just-registered instant name from the wrapper into `username`, and
     * the primary stage then re-registered 'fhjf-2'). Only the secondary's
     * STATUS may advance.
     */
    @Test
    fun secondaryBroadcast_advancesOnlyItsStatus_neverTheNames() {
        val record = dualRecord()
        advanceRecordForSdkDpnsBroadcast(record, UsernameType.Secondary, contestable = false)
        assertEquals("fhjf", record.username)
        assertEquals("fhjf-2", record.usernameSecondary)
        assertEquals(UsernameStatus.CONFIRMED, record.usernameSecondaryStatus)
        assertNull(record.usernameStatus)
    }

    @Test
    fun primaryBroadcast_contested_leavesStatusToTheVotingTail() {
        val record = dualRecord()
        advanceRecordForSdkDpnsBroadcast(record, UsernameType.Primary, contestable = true)
        assertEquals("fhjf", record.username)
        assertNull(record.usernameStatus)
    }

    @Test
    fun primaryBroadcast_nonContested_confirms() {
        val record = dualRecord(primary = "alice2", secondary = null)
        advanceRecordForSdkDpnsBroadcast(record, UsernameType.Primary, contestable = false)
        assertEquals(UsernameStatus.CONFIRMED, record.usernameStatus)
    }

    // ── Corrupted-dual detection + claimed-record repair ─────────────────

    @Test
    fun clobberDetection_firesOnlyOnIdenticalDualNames() {
        // The S22 record after the 11.10.51 clobber.
        assertTrue(isDualPrimaryClobbered("fhjf-2", "fhjf-2"))
        // Healthy dual, single-name, and empty records never fire.
        assertFalse(isDualPrimaryClobbered("fhjf", "fhjf-2"))
        assertFalse(isDualPrimaryClobbered("fhjf", null))
        assertFalse(isDualPrimaryClobbered(null, "fhjf-2"))
        assertFalse(isDualPrimaryClobbered(null, null))
    }

    /**
     * THE S22 COMPLETION PATH: the clobbered record (fhjf-2/fhjf-2), repaired
     * by the user re-entering 'fhjf' on the retry-with-new-username surface —
     * the primary is restored, the registered instant name is untouched.
     */
    @Test
    fun claimedRecordRepair_restoresThePrimary_keepsTheRegisteredSecondary() {
        val record = dualRecord(
            state = IdentityCreationState.USERNAME_REGISTERING,
            primary = "fhjf-2",
            secondary = "fhjf-2"
        )
        repairClaimedInviteRecordNames(record, newPrimary = "fhjf", newSecondary = null)
        assertEquals("fhjf", record.username)
        assertEquals("fhjf-2", record.usernameSecondary)
        // The repaired shape is no longer detected as clobbered, and the
        // stages resume exactly where they were: secondary skips, primary
        // registers.
        assertFalse(isDualPrimaryClobbered(record.username, record.usernameSecondary))
        assertFalse(
            sdkInviteDpnsShouldRegister(record.creationState, UsernameType.Secondary)
        )
        assertTrue(
            sdkInviteDpnsShouldRegister(record.creationState, UsernameType.Primary)
        )
    }

    @Test
    fun claimedRecordRepair_dropsTheSaltOfAReplacedName() {
        val record = dualRecord(primary = "fhjf-2", secondary = null)
        record.preorderSalt = byteArrayOf(1, 2, 3)
        record.preorderSaltSecondary = byteArrayOf(4, 5, 6)

        repairClaimedInviteRecordNames(record, newPrimary = "fhjf", newSecondary = "fhjf-3")

        assertNull(record.preorderSalt)
        assertNull(record.preorderSaltSecondary)
    }

    @Test
    fun claimedRecordRepair_keepsTheSaltOfAnUnchangedName() {
        val record = dualRecord(primary = "fhjf", secondary = null)
        record.preorderSalt = byteArrayOf(1, 2, 3)

        repairClaimedInviteRecordNames(record, newPrimary = "fhjf", newSecondary = null)

        assertTrue(byteArrayOf(1, 2, 3).contentEquals(record.preorderSalt))
    }

    @Test
    fun claimedRecordRepair_neverOverwritesAnExistingSecondary() {
        val record = dualRecord(primary = "fhjf-2", secondary = "fhjf-2")
        repairClaimedInviteRecordNames(record, newPrimary = "fhjf", newSecondary = "other9")
        assertEquals("fhjf-2", record.usernameSecondary)
    }

    @Test
    fun claimedRecordRepair_fillsAMissingSecondary_andToleratesNulls() {
        val record = dualRecord(primary = "fhjf", secondary = null)
        repairClaimedInviteRecordNames(record, newPrimary = null, newSecondary = "fhjf-2")
        assertEquals("fhjf", record.username)
        assertEquals("fhjf-2", record.usernameSecondary)
    }

    @Test
    fun `dual primary clobber is detected in NORMALIZED form too`() {
        // recoverUsernames rewrites names to the DPNS normalized label, so the
        // clobber can arrive as the secondary's normalized form — raw equality
        // missed it (S21 2026-08-18: primary "br1m0ztest3" vs secondary
        // "brimoztest3").
        assertTrue(isDualPrimaryClobbered("br1m0ztest3", "brimoztest3"))
        // Distinct names — healthy dual record — still never trip.
        assertFalse(isDualPrimaryClobbered("brimoztest", "brimoztest3"))
    }

    @Test
    fun `an SDK-claimed invite leaves its verification link to the one SDK publisher`() {
        // its name registered through the SDK, which recorded the obligation the
        // VerifyLinkReconciler publishes: an inline publish here would create it twice
        org.junit.Assert.assertFalse(publishesVerifyLinkInline(sdkClaimedInvite = true))
        org.junit.Assert.assertTrue("the legacy dashj creation still publishes it", publishesVerifyLinkInline(sdkClaimedInvite = false))
    }
}
