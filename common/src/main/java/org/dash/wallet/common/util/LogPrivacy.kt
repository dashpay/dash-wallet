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

package org.dash.wallet.common.util

import org.dash.wallet.common.payments.parsers.AddressNetwork
import java.net.URI
import java.net.URISyntaxException

/**
 * How a log line may show the material rule 6.1 of docs/code-knowledge/06-security-and-logging.md
 * covers: gift card numbers and PINs, payment URLs, invitation material.
 *
 * In full only on a test network (testnet, staging, devnet), where it has no value; on mainnet only
 * its length, or a URL's scheme and host. Service credentials (tokens, passwords, one-time codes,
 * API keys) are never logged on any network, and do not go through here.
 */
object LogPrivacy {
    /**
     * Whether 6.1 material may be logged in full on [networkId]: only on a known Dash test network,
     * testnet (which staging builds use too) or a devnet (`org.dash.dev`, `org.dash.dev.<name>`).
     * Any other id, unknown or mainnet, is treated as mainnet. Never decided by `BuildConfig.DEBUG`:
     * a mainnet debug build (`prodDebug`) uses the live services.
     */
    @JvmStatic
    fun fullDetail(networkId: String?): Boolean = networkId == AddressNetwork.ID_TESTNET ||
        networkId == AddressNetwork.ID_DEVNET ||
        networkId?.startsWith(AddressNetwork.ID_DEVNET + ".") == true

    /** [value] as a log line may show it: in full when [fullDetail], otherwise only its length. */
    @JvmStatic
    fun value(value: CharSequence?, fullDetail: Boolean): String = when {
        value == null -> "null"
        fullDetail -> value.toString()
        else -> "<${value.length} chars>"
    }

    /** [url] as a log line may show it: in full when [fullDetail], otherwise its scheme and host. */
    @JvmStatic
    fun url(url: String?, fullDetail: Boolean): String {
        if (url == null) return "null"
        if (fullDetail) return url
        return try {
            val uri = URI(url)
            if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else "<${url.length} chars>"
        } catch (e: URISyntaxException) {
            "<${url.length} chars>"
        }
    }
}
