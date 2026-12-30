/*
 * Copyright 2022 Dash Core Group.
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

package org.dash.wallet.common.payments.parsers

import org.dash.wallet.common.payments.bip70.PaymentProtocolException
import org.dash.wallet.common.util.ResourceString

/**
 * A payment input that could not be parsed. Callers log this exception and put its message in
 * support emails, and a parser's own exception can repeat the input or the invoice's payment URL,
 * so it keeps only the type and stack trace of [innerException] (rule 6.2), never its message.
 * The one cause it carries is a typed expiry, whose message is dates only: callers look up an
 * earlier submission by its request hash. [localizedMessage] is for the screen, not for a log.
 */
class PaymentIntentParserException(
    innerException: Exception,
    val localizedMessage: ResourceString
) : Exception(innerException.javaClass.simpleName, innerException as? PaymentProtocolException.Expired) {
    /** The input is a payment URI whose address belongs to another network. */
    val isWrongNetwork: Boolean = innerException.isPaymentUriParseError &&
        innerException.message?.contains(MISMATCHED_NETWORK) == true

    init {
        stackTrace = innerException.stackTrace
    }

    internal companion object {
        const val MISMATCHED_NETWORK = "mismatched network"
    }
}
