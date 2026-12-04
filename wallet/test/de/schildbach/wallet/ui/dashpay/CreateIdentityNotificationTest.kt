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

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.LifecycleService
import de.schildbach.wallet.Constants
import de.schildbach.wallet.ui.INVITE_ALREADY_USED_MESSAGE
import de.schildbach.wallet.ui.main.MainActivity
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class CreateIdentityNotificationTest {
    class HostService : LifecycleService()

    private fun postedError(isInvite: Boolean, terminal: Boolean): Notification {
        val service = Robolectric.buildService(HostService::class.java).create().get()
        CreateIdentityNotification(service, mockk(relaxed = true)).displayErrorAndStopService(isInvite, terminal)
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(manager).getNotification(Constants.NOTIFICATION_ID_DASHPAY_CREATE_IDENTITY_ERROR)
        return requireNotNull(posted)
    }

    @Test
    fun `a terminal failure offers no retry and opens the app`() {
        for (isInvite in listOf(true, false)) {
            val notification = postedError(isInvite, terminal = true)

            assertNull(notification.actions)
            assertTrue(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
            val opened = shadowOf(requireNotNull(notification.contentIntent)).savedIntent
            assertEquals(MainActivity::class.java.name, opened.component?.className)
        }
    }

    @Test
    fun `a retryable failure keeps its retry action`() {
        for (isInvite in listOf(true, false)) {
            val notification = postedError(isInvite, terminal = false)

            assertEquals(1, notification.actions.size)
            assertNull(notification.contentIntent)
        }
    }

    @Test
    fun `invite already used and name-change failures are terminal`() {
        assertTrue(isTerminalIdentityCreationError("IllegalStateException: $INVITE_ALREADY_USED_MESSAGE"))
        assertTrue(isTerminalIdentityCreationError(INVITE_ALREADY_USED_MESSAGE))
        assertTrue(isTerminalIdentityCreationError("InvalidStateTransitionException: DuplicateUniqueIndexError"))
        assertTrue(
            isTerminalIdentityCreationError(
                "IllegalStateException: invite primary username was lost — request the primary username again"
            )
        )
    }

    @Test
    fun `other failures stay retryable`() {
        assertFalse(isTerminalIdentityCreationError(null))
        assertFalse(isTerminalIdentityCreationError("IllegalStateException: missing domain document for alice3"))
        assertFalse(isTerminalIdentityCreationError("IllegalStateException: shielded invite claim outcome unconfirmed"))
        assertFalse(
            isTerminalIdentityCreationError(
                "IllegalStateException: cannot determine whether Invite has already been used"
            )
        )
        assertFalse(
            isTerminalIdentityCreationError(
                "IllegalStateException: invite username registration did not complete (retryable): timeout"
            )
        )
    }
}
