/* Copyright 2026 Dash Core Group. SPDX-License-Identifier: GPL-3.0-or-later */
package de.schildbach.wallet.ui.more.connections.protocol

import org.bitcoinj.core.Base58
import java.net.URLEncoder
import java.util.Base64

/**
 * The wallet reads a login request only from `dashpay://connect`. The shared vectors in
 * `app-connect-vectors.json` still carry theirs as a `dash-key:` URI, so tests move the same body,
 * network and callback onto `dashpay://connect` with [connectUriFor].
 */
internal fun connectUri(body: ByteArray, network: String = "d", callback: String? = null): String =
    buildString {
        append("dashpay://connect?v=2&n=").append(network)
        append("&r=").append(Base64.getUrlEncoder().withoutPadding().encodeToString(body))
        callback?.let { append("&cb=").append(URLEncoder.encode(it, "UTF-8")) }
    }

/** The `dashpay://connect` URI carrying the body, network and callback of a vector's `dash-key:` [legacyUri]. */
internal fun connectUriFor(legacyUri: String): String {
    val query = AppConnectParser.query(legacyUri.substringAfter('?'))
    return connectUri(Base58.decode(legacyUri.substringAfter(':').substringBefore('?')),
        query.getValue("n"), query["cb"])
}

/** Parses a vector's request, given as a `dash-key:` URI, from its `dashpay://connect` form. */
internal fun parseVectorRequest(legacyUri: String): DashKeyRequest =
    DashConnectUri.parseConnectRequest(connectUriFor(legacyUri))
