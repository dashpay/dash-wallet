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

package de.schildbach.wallet.ui.main

import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.service.platform.sdk.SdkTransparentUsernameCreation
import de.schildbach.wallet.service.platform.sdk.VOTE_STATE_UNAVAILABLE
import org.junit.Assert.assertEquals
import org.junit.Test

/** The home tile's "Try again" after a name-only retry stopped with an error. */
class IdentityRetryRouteTest {
    private val nameOnlyError = SdkTransparentUsernameCreation.NAME_ONLY_RETRY_ERROR + ": domain document rejected"

    @Test
    fun `a name-only retry error goes back to the name-only retry, never to CreateIdentityService`() {
        assertEquals(IdentityRetryRoute.NAME_ONLY, identityRetryRoute(nameOnlyError, restoring = false, usingInvite = false))
    }

    @Test
    fun `a name-only failure because the name is taken asks for a new name instead`() {
        listOf(
            "Document transitions with duplicate unique properties",
            "DuplicateUniqueIndexError",
            "missing domain document for alice3"
        ).forEach { cause ->
            assertEquals(
                cause,
                IdentityRetryRoute.NEW_NAME,
                identityRetryRoute(SdkTransparentUsernameCreation.NAME_ONLY_RETRY_ERROR + ": " + cause, restoring = false, usingInvite = false)
            )
        }
    }

    @Test
    fun `other errors keep their routes`() {
        assertEquals(IdentityRetryRoute.RESTORE, identityRetryRoute("x", restoring = true, usingInvite = false))
        assertEquals(IdentityRetryRoute.LEGACY, identityRetryRoute("x", restoring = false, usingInvite = false))
        assertEquals(IdentityRetryRoute.INVITE, identityRetryRoute("x", restoring = false, usingInvite = true))
    }

    // ---- a tap on the tile of a creation that stopped with an error ------------------------

    /**
     * The vote state of the requested name could not be read. Nothing says the name is gone, so
     * the tap retries the step. It used to fall into "any other error at this step asks for a new
     * name", which sent the owner of a registered, paid request to pick another one.
     */
    @Test
    fun `an unreadable vote state retries and never asks for a new name`() {
        listOf(
            "$VOTE_STATE_UNAVAILABLE for alice",
            "$VOTE_STATE_UNAVAILABLE or incomplete",
            "java.lang.IllegalStateException: $VOTE_STATE_UNAVAILABLE for alice"
        ).forEach { error ->
            IdentityCreationState.values().forEach { state ->
                assertEquals("$state: $error", FailedCreationCardAction.RETRY, failedCreationCardAction(state, error))
            }
        }
    }

    @Test
    fun `the other tile-tap decisions are unchanged`() {
        // A request check that failed for another reason still asks for a new name...
        assertEquals(
            FailedCreationCardAction.NEW_NAME,
            failedCreationCardAction(
                IdentityCreationState.REQUESTED_NAME_CHECKING,
                "alice does not have someone as a contender"
            )
        )
        assertEquals(
            FailedCreationCardAction.NEW_NAME,
            failedCreationCardAction(
                IdentityCreationState.REQUESTED_NAME_CHECKING,
                "invalid quorum: quorum not found; invalid peer certificate: certificate expired"
            )
        )
        // ...except the stale-node error, which is only shown.
        assertEquals(
            FailedCreationCardAction.SHOW_ERROR,
            failedCreationCardAction(IdentityCreationState.REQUESTED_NAME_CHECKING, "invalid quorum: quorum not found")
        )
        // A name that is taken asks for a new one while a name is being registered, and only then.
        listOf(
            "Document transitions with duplicate unique properties",
            "missing domain document for alice3",
            "DuplicateUniqueIndexError",
            "primary username was lost"
        ).forEach { cause ->
            assertEquals(
                cause,
                FailedCreationCardAction.NEW_NAME,
                failedCreationCardAction(IdentityCreationState.USERNAME_REGISTERING, cause)
            )
            assertEquals(
                cause,
                FailedCreationCardAction.NEW_NAME,
                failedCreationCardAction(IdentityCreationState.USERNAME_SECONDARY_REGISTERING, cause)
            )
            assertEquals(
                cause,
                FailedCreationCardAction.SHOW_ERROR,
                failedCreationCardAction(IdentityCreationState.IDENTITY_REGISTERING, cause)
            )
        }
        assertEquals(
            FailedCreationCardAction.SHOW_ERROR,
            failedCreationCardAction(IdentityCreationState.USERNAME_REGISTERING, "something else")
        )
    }
}
