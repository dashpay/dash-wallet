/*
 * Copyright 2024 Dash Core Group.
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
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.dash.wallet.integrations.maya.payments.parsers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dash.wallet.common.R
import org.dash.wallet.common.data.PaymentIntent
import org.dash.wallet.common.payments.parsers.AddressFormatException
import org.dash.wallet.common.payments.parsers.PaymentIntentParserException
import org.dash.wallet.common.util.ResourceString
import org.slf4j.LoggerFactory

/**
 * Parser for Zcash (ZEC) payment intents.
 *
 * Supports transparent t-addresses (`t1...`, `t3...`), Sapling shielded addresses (`zs1...`),
 * and unified addresses (`u1...`).
 */
class ZcashPaymentIntentParser : MayaPaymentIntentParser("ZEC", "zcash", "ZEC.ZEC", "z") {
    private val log = LoggerFactory.getLogger(ZcashPaymentIntentParser::class.java)
    private val addressParser = ZcashAddressParser()

    override suspend fun parse(input: String): PaymentIntent = withContext(Dispatchers.Default) {
        if (input.startsWith("$uriPrefix:") || input.startsWith("${uriPrefix.uppercase()}:")) {
            try {
                val address = validate(input.substring(uriPrefix.length + 1))
                return@withContext createPaymentIntent(address)
            } catch (ex: Exception) {
                log.info("got invalid uri of {} chars: {}", input.length, ex.javaClass.simpleName)
                throw PaymentIntentParserException(
                    ex,
                    ResourceString(R.string.error, listOf(input))
                )
            }
        } else if (addressParser.exactMatch(input)) {
            try {
                return@withContext createPaymentIntent(normalizeShielded(input))
            } catch (ex: Exception) {
                log.info("got invalid address: {}", ex.javaClass.simpleName)
                throw PaymentIntentParserException(
                    ex,
                    ResourceString(R.string.error, listOf())
                )
            }
        }
        log.info("cannot classify as ZEC address: input of {} chars", input.length)
        throw PaymentIntentParserException(
            IllegalArgumentException("unrecognised input"),
            ResourceString(R.string.error, listOf(input))
        )
    }

    /**
     * Shielded/unified addresses are bech32 and may be scanned all-caps; lowercase is
     * canonical. Transparent t-addresses are Base58 (case-sensitive) — left untouched.
     */
    private fun normalizeShielded(address: String) =
        if (address.startsWith("t")) address else address.lowercase()

    /** URI payloads get the same validation as bare addresses before reaching the swap memo. */
    private fun validate(address: String): String {
        if (!addressParser.exactMatch(address)) {
            throw AddressFormatException("not a valid $currency address")
        }
        return normalizeShielded(address)
    }
}
