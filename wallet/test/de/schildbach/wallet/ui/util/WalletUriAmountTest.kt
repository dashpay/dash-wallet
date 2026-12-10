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

package de.schildbach.wallet.ui.util

import org.bitcoinj.core.Coin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * [WalletUri.parseAmount]: the `amount` of an exported `dashwallet://` link is untrusted, so it
 * goes through the bounded common parser, never dashj's (which expands "1e999999999" until memory
 * runs out). Bad amounts still throw [IllegalArgumentException], as before.
 */
class WalletUriAmountTest {

    @Test(timeout = 5_000)
    fun `a huge exponent is refused quickly with IllegalArgumentException`() {
        assertThrows(IllegalArgumentException::class.java) { WalletUri.parseAmount("1e999999999") }
        assertThrows(IllegalArgumentException::class.java) { WalletUri.parseAmount("1e-999999999") }
        assertThrows(IllegalArgumentException::class.java) { WalletUri.parseAmount("1" + "0".repeat(200)) }
    }

    @Test
    fun `malformed amounts still throw IllegalArgumentException`() {
        assertThrows(IllegalArgumentException::class.java) { WalletUri.parseAmount("abc") }
        assertThrows(IllegalArgumentException::class.java) { WalletUri.parseAmount("") }
    }

    @Test
    fun `valid amounts parse to the same dashj Coin as before`() {
        for (amount in listOf("0", "1", "0.10", "21000000", "0.00000001", "1.5E-7")) {
            assertEquals(amount, Coin.parseCoin(amount), WalletUri.parseAmount(amount))
        }
    }
}
