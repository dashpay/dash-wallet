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

package de.schildbach.wallet.ui.payments

import androidx.fragment.app.FragmentActivity
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.dash.wallet.common.data.SecuritySystemStatus
import org.dash.wallet.common.services.AuthenticationManager
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [authenticateThenSubmit], the Confirm handoff of External Send and Internal Transfer: always the
 * PIN (an Advanced payment has no enforceable upper bound on the debit), and a submit only after
 * a successful authentication.
 */
class SpendAuthenticationTest {

    /** Records every suspend [authenticate] call's `pinOnly` and answers [result]. */
    private class RecordingAuthManager(private val result: String?) : AuthenticationManager {
        val pinOnlyCalls = mutableListOf<Boolean>()

        override suspend fun authenticate(activity: FragmentActivity, pinOnly: Boolean): String? {
            pinOnlyCalls += pinOnly
            return result
        }

        override fun authenticate(activity: FragmentActivity, pinOnly: Boolean, callback: (String?) -> Unit) =
            throw UnsupportedOperationException("the callback overload is not the Advanced payments' handoff")

        override suspend fun signMessage(address: String, message: String): String = throw UnsupportedOperationException()
        override fun getHealth(): SecuritySystemStatus = throw UnsupportedOperationException()
        override fun observeHealth(): Flow<SecuritySystemStatus> = throw UnsupportedOperationException()
    }

    private val activity = mockk<FragmentActivity>()

    @Test
    fun `asks for the PIN only, and submits once after a successful authentication`() = runBlocking {
        val auth = RecordingAuthManager("1234")
        var submits = 0
        authenticateThenSubmit(auth, activity) { submits++ }
        assertEquals(listOf(true), auth.pinOnlyCalls)
        assertEquals(1, submits)
    }

    @Test
    fun `a cancelled or failed authentication submits nothing`() = runBlocking {
        val auth = RecordingAuthManager(null)
        var submits = 0
        authenticateThenSubmit(auth, activity) { submits++ }
        assertEquals(listOf(true), auth.pinOnlyCalls)
        assertEquals(0, submits)
    }
}
