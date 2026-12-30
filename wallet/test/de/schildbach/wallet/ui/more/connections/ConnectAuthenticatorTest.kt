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

package de.schildbach.wallet.ui.more.connections

import androidx.fragment.app.FragmentActivity
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.dash.wallet.common.Configuration
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.AuthenticationManager
import org.dash.wallet.common.ui.LockScreenHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectAuthenticatorTest {
    private var locks = 5L
    private val activity = mockk<FragmentActivity>(moreInterfaces = arrayOf(LockScreenHost::class)) {
        every { (this@mockk as LockScreenHost).lockCount } answers { locks }
    }

    /** Whether each prompt accepted only the PIN. */
    private val prompts = mutableListOf<Boolean>()
    private var answer: String? = "1234"
    private val authentication = mockk<AuthenticationManager> {
        coEvery { authenticate(activity, capture(prompts)) } answers { duringPrompt(); answer }
    }
    private var duringPrompt: () -> Unit = {}
    private var confirmsSpending = true
    private val config = mockk<Configuration> {
        every { biometricLimit } returns 0.5f
        every { spendingConfirmationEnabled } answers { confirmsSpending }
    }
    private val authenticator = ConnectAuthenticator(authentication, config)

    @Test
    fun `biometrics are enough below the limit only, and never for a risky request`() = runTest {
        authenticator.authenticate(activity, Dash(0))
        authenticator.authenticate(activity, Dash(49_999_999))
        authenticator.authenticate(activity, Dash(50_000_000))
        authenticator.authenticate(activity, Dash(0), alwaysPin = true)
        assertEquals(listOf(false, false, true, true), prompts)
    }

    @Test
    fun `a prompt that is cancelled approves nothing`() = runTest {
        answer = null
        assertFalse(authenticator.authenticate(activity, Dash(0)))
        confirmsSpending = false
        assertFalse(authenticator.authenticate(activity, Dash(0)))
        assertEquals(2, prompts.size)
    }

    @Test
    fun `a lock ends what was authenticated before or during it`() = runTest {
        confirmsSpending = false
        assertFalse(authenticator.isCurrent(activity))
        assertTrue(authenticator.authenticate(activity, Dash(0)))
        assertTrue(authenticator.isCurrent(activity))
        locks++
        assertFalse(authenticator.isCurrent(activity))
        duringPrompt = { locks++ }
        assertFalse("locked behind the prompt", authenticator.authenticate(activity, Dash(0)))
        duringPrompt = {}
        assertTrue(authenticator.authenticate(activity, Dash(0)))
        assertEquals("each asked again", 3, prompts.size)
    }

    @Test
    fun `without spending confirmation one sheet asks once, except for a risky request`() = runTest {
        confirmsSpending = false
        assertTrue(authenticator.authenticate(activity, Dash(0)))
        assertTrue(authenticator.authenticate(activity, Dash(0)))
        assertEquals(1, prompts.size)
        assertTrue(authenticator.authenticate(activity, Dash(0), alwaysPin = true))
        assertEquals(listOf(false, true), prompts)
        val another = ConnectAuthenticator(authentication, config)
        another.authenticate(activity, Dash(0))
        assertEquals("another sheet asks again", 3, prompts.size)
        another.authenticate(activity, Dash(50_000_000))
        assertEquals("biometrics do not cover an amount above their limit", listOf(false, true, false, true), prompts)
        another.authenticate(activity, Dash(50_000_000))
        assertEquals(4, prompts.size)
    }
}
