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

package org.dash.wallet.common.ui.receive

import org.junit.Assert.assertEquals
import org.junit.Test

/** QA D-60S3-01: Share must hand out the same payment request Copy does. */
class ShareableReceiveTextTest {
    private val coreAddress = "yYkcrv23v5QNW7hcMg2ArF1Vguahassa7e"

    @Test
    fun coreRequestWithAmountAndUsernameSharesTheFullUri() {
        val uri = "dash:$coreAddress?amount=0.17749819&user=test-external-send-3"
        assertEquals(uri, shareableReceiveText(coreAddress, uri, hasRequest = true))
    }

    @Test
    fun presetNonCoreRequestSharesThePresetUri() {
        val shielded = "tdash1zshieldedexampleaddress"
        val preset = "dash:$shielded?amount=0.5"
        assertEquals(preset, shareableReceiveText(shielded, preset, hasRequest = true))
    }

    @Test
    fun noAmountSharesTheBareAddress() {
        // The main Receive page: the QR URI may carry the username, but with no amount the
        // address alone is shared, as before.
        val uri = "dash:$coreAddress?user=test-external-send-3"
        assertEquals(coreAddress, shareableReceiveText(coreAddress, uri, hasRequest = false))
    }

    @Test
    fun requestFlaggedButEmptyUriFallsBackToTheAddress() {
        assertEquals(coreAddress, shareableReceiveText(coreAddress, "", hasRequest = true))
    }
}
