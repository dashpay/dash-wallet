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

package de.schildbach.wallet.security

import org.junit.Assert.assertEquals
import org.junit.Test

class SecurityFunctionsBiometricErrorTest {
    private fun answers(usePin: Boolean?, pin: String? = "1234"): Pair<List<String?>, Int> {
        val answers = mutableListOf<String?>()
        var pinAsked = 0
        onBiometricErrorChoice(usePin, askPin = { onPin -> pinAsked++; onPin(pin) }) { answers += it }
        return answers to pinAsked
    }

    @Test
    fun dismissingTheBiometricErrorDialog_completesTheAuthentication_unauthenticated() {
        // Dismiss (false) and Back / outside (null) used to leave the caller waiting forever.
        assertEquals(listOf<String?>(null) to 0, answers(false))
        assertEquals(listOf<String?>(null) to 0, answers(null))
    }

    @Test
    fun switchingToThePin_completesWithThePinsAnswer_once() {
        assertEquals(listOf<String?>("1234") to 1, answers(true))
        // The PIN dialog dismissed: still exactly one, unauthenticated, answer.
        assertEquals(listOf<String?>(null) to 1, answers(true, pin = null))
    }
}
