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

package org.dash.wallet.features.exploredash

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.dash.wallet.features.exploredash.ui.dashspend.DashSpendUserAuthFragment.Companion.isSubmitEditorAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * One press of the keyboard's action key must submit the auth form once. The event sequences
 * below are the ones a hardware Enter delivered to the listener on an API 36 emulator: a quick
 * press is ACTION_DOWN then ACTION_UP, a held press adds an auto-repeat ACTION_DOWN between them.
 */
@RunWith(RobolectricTestRunner::class)
class DashSpendUserAuthSubmitTest {
    private val next = EditorInfo.IME_ACTION_NEXT

    private fun key(action: Int, repeat: Int = 0) =
        KeyEvent(0L, 0L, action, KeyEvent.KEYCODE_ENTER, repeat)

    private fun submits(vararg events: KeyEvent?) = events.count { isSubmitEditorAction(next, it) }

    @Test
    fun onScreenKeyboardActionSubmits() {
        assertTrue(isSubmitEditorAction(next, null))
    }

    @Test
    fun quickHardwareEnterSubmitsOnce() {
        assertEquals(1, submits(key(KeyEvent.ACTION_DOWN), key(KeyEvent.ACTION_UP)))
    }

    @Test
    fun heldHardwareEnterSubmitsOnce() {
        assertEquals(
            1,
            submits(
                key(KeyEvent.ACTION_DOWN),
                key(KeyEvent.ACTION_DOWN, repeat = 1),
                key(KeyEvent.ACTION_DOWN, repeat = 2),
                key(KeyEvent.ACTION_UP)
            )
        )
    }

    @Test
    fun hardwareEnterWithoutKeyUpStillSubmits() {
        // ACTION_UP is not delivered for every press, so the first ACTION_DOWN must submit.
        assertEquals(1, submits(key(KeyEvent.ACTION_DOWN)))
    }

    @Test
    fun otherActionsDoNotSubmit() {
        assertFalse(isSubmitEditorAction(EditorInfo.IME_NULL, key(KeyEvent.ACTION_DOWN)))
        assertFalse(isSubmitEditorAction(EditorInfo.IME_ACTION_DONE, null))
    }
}
