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

import android.app.Application
import android.net.Uri
import de.schildbach.wallet.Constants
import org.bitcoinj.core.Coin
import org.bitcoinj.core.Address
import org.bitcoinj.core.ECKey
import java.math.BigInteger
import org.dash.wallet.common.payments.parsers.PaymentURI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [WalletUri.parse] refuses a payment link whose `amount` is invalid with [PaymentURI.ParseException],
 * the exported handler's invalid-link path, so [WalletUri.isPaymentUri] / [WalletUri.getAmount]
 * never throw on the activity thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29], manifest = Config.NONE)
class WalletUriParseTest {
    /** An address of the flavor's own network (testnet or mainnet), so the success cases hold in every flavor. */
    private val address = Address.fromKey(Constants.NETWORK_PARAMETERS, ECKey.fromPrivate(BigInteger.valueOf(7L))).toBase58()

    private fun link(amount: String): Uri =
        Uri.parse("${WalletUri.SCHEME}://?pay=$address&amount=$amount&sender=test")

    @Test
    fun `an invalid amount is an invalid link, not an exception`() {
        for (bad in listOf(
            "0".repeat(100) + "1", // a decimal padded with leading zeros past the length bound
            "1e999999999",
            "abc",
            "0.000000001"
        )) {
            assertThrows(bad.take(16), PaymentURI.ParseException::class.java) { WalletUri.parse(link(bad)) }
        }
    }

    @Test
    fun `a negative amount is an invalid link, not a crash later`() {
        assertThrows(PaymentURI.ParseException::class.java) { WalletUri.parse(link("-1")) }
        assertThrows(PaymentURI.ParseException::class.java) { WalletUri.parse(link("-0.00000001")) }
    }

    @Test
    fun `anything else unchecked in the parse is an invalid link`() {
        // An opaque URI: Uri.getQueryParameter would throw UnsupportedOperationException.
        assertThrows(PaymentURI.ParseException::class.java) {
            WalletUri.parse(Uri.parse("${WalletUri.SCHEME}:pay=$address&amount=1"))
        }
        // A malformed pay address.
        assertThrows(PaymentURI.ParseException::class.java) {
            WalletUri.parse(Uri.parse("${WalletUri.SCHEME}://?pay=notanaddress&amount=1&sender=test"))
        }
    }

    @Test
    fun `a valid amount still parses as a payment link`() {
        val uri = WalletUri.parse(link("0.5"))
        assertTrue(uri.isPaymentUri)
        assertEquals(Coin.valueOf(50_000_000L), uri.amount)
    }
}
