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
import org.dash.wallet.common.payments.parsers.Bech32AddressParser
import org.dash.wallet.common.payments.parsers.PaymentIntentParserException
import org.dash.wallet.common.util.ResourceString
import org.slf4j.LoggerFactory

open class Bech32PaymentIntentParser(
    currency: String,
    uriPrefix: String,
    prefix: String,
    length: Int,
    asset: String,
    shortAsset: String? = null
) : MayaPaymentIntentParser(currency, uriPrefix, asset, shortAsset) {

    private val log = LoggerFactory.getLogger(Bech32PaymentIntentParser::class.java)
    private val addressParser = Bech32AddressParser(prefix, length)
    override suspend fun parse(input: String): PaymentIntent = withContext(Dispatchers.Default) {
        if (input.startsWith("$uriPrefix:") || input.startsWith("${uriPrefix.uppercase()}:")) {
            try {
                val address = validate(input.substring(uriPrefix.length + 1))
                return@withContext createPaymentIntent(address)
            } catch (ex: Exception) {
                log.info("got invalid uri of {} chars: {}", input.length, ex.javaClass.simpleName)
                throw PaymentIntentParserException(
                    ex,
                    ResourceString(
                        R.string.error,
                        listOf(input)
                    )
                )
            }
        } else if (input.startsWith("$currency:") || input.startsWith("${currency.uppercase()}:")) {
            try {
                val address = validate(input.substring(currency.length + 1))
                return@withContext createPaymentIntent(address)
            } catch (ex: Exception) {
                log.info("got invalid uri of {} chars: {}", input.length, ex.javaClass.simpleName)
                throw PaymentIntentParserException(
                    ex,
                    ResourceString(
                        R.string.error,
                        listOf(input)
                    )
                )
            }
        } else if (addressParser.exactMatch(input)) {
            try {
                return@withContext createPaymentIntent(input.lowercase())
            } catch (ex: Exception) {
                log.info("got invalid address: {}", ex.javaClass.simpleName)
                throw PaymentIntentParserException(
                    ex,
                    ResourceString(
                        R.string.error,
                        listOf()
                    )
                )
            }
        }

        log.info("cannot classify: input of {} chars", input.length)
        throw PaymentIntentParserException(
            IllegalArgumentException("unrecognised input"),
            ResourceString(
                R.string.error,
                listOf(input)
            )
        )
    }

    /**
     * A URI scheme prefix says nothing about the payload that follows it, so the payload gets
     * the same validation as a bare address before it can reach the swap memo. A valid bech32
     * address may be scanned all-uppercase (QR alphanumeric mode); lowercase is the canonical
     * form expected in the memo.
     */
    private fun validate(address: String): String {
        if (!addressParser.exactMatch(address)) {
            throw AddressFormatException("not a valid $currency address")
        }
        return address.lowercase()
    }
}
