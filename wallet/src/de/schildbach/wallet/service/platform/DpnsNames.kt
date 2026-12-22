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

package de.schildbach.wallet.service.platform

/**
 * The DPNS name rules the wallet applies locally, owned by the wallet so that comparing, keying
 * and classifying usernames needs neither the legacy `org.dashj.platform` client nor the Kotlin
 * SDK's native library. Pure: no network call, no SDK runtime, safe on any thread and in host
 * unit tests.
 *
 * The Kotlin SDK computes the same normalization natively (`Sdk.dpns.normalizeLabel`), but only
 * through an `Sdk` instance and its JNI library, which the callers here (Room entities, list
 * adapters, comparisons made before the SDK has started) do not have.
 */
object DpnsNames {
    /** The parent domain every wallet username is registered under. */
    const val DEFAULT_PARENT_DOMAIN = "dash"

    /** The DPNS domain document type, qualified by its app name. */
    const val DOMAIN_DOCUMENT = "dpns.domain"

    /** The DPNS contract's contested-name pattern, applied there to a normalized label. */
    private val CONTESTABLE = Regex("^[a-zA-Z01-]{3,19}$")

    /**
     * The homograph-safe form Platform indexes and contests names under: lowercase, then `o` to
     * `0` and `i` and `l` to `1` (`Oxford` becomes `0xf0rd`). The same rule as Platform's
     * `convert_to_homograph_safe_chars` and the legacy `Names.normalizeString`.
     */
    fun normalizeLabel(text: String): String = text.lowercase()
        .replace('o', '0')
        .replace('i', '1')
        .replace('l', '1')

    /**
     * Whether [username] falls under masternode voting when registered: 3 to 19 characters, each
     * a letter, `0`, `1` or `-`. A name with any other digit, or 20 or more characters, is not
     * contestable. Callers pass the label as typed or already normalized; both give the same
     * answer for a label that is valid DPNS, because normalizing only maps letters to `0` and `1`.
     */
    fun isUsernameContestable(username: String): Boolean = CONTESTABLE.matches(username)
}
