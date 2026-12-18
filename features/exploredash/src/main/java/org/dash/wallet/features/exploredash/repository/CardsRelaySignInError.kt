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

package org.dash.wallet.features.exploredash.repository

/**
 * CardsRelay refusals of `POST /login` and `POST /verify-email` that the sign-in screens explain, read from
 * the parsed [CardsRelayApiError]. Branches on the body's `code` (or 503), never on its `message`.
 * Anything else keeps the screen's generic message.
 */
sealed class CardsRelaySignInError {
    /** CODE_INVALID: the code is wrong. [attemptsLeft] is null when CardsRelay did not say. */
    data class CodeInvalid(val attemptsLeft: Int?) : CardsRelaySignInError()

    /** CODE_EXPIRED: codes last 10 minutes; the user needs a new one. */
    object CodeExpired : CardsRelaySignInError()

    /** TOO_MANY_ATTEMPTS: too many wrong codes. Wait [wait] (null: not given), then ask for a new code. */
    data class TooManyAttempts(val wait: RetryWait?) : CardsRelaySignInError()

    /** RATE_LIMITED: too many codes or requests (5 codes per email per hour). Wait [wait] (null: not given). */
    data class RateLimited(val wait: RetryWait?) : CardsRelaySignInError()

    /** 503: a problem on CardsRelay's side. Try again; nothing about the sign-in is wrong. */
    object TemporarilyUnavailable : CardsRelaySignInError()

    /** VALIDATION_ERROR: CardsRelay refused the email (on /login) or the code's format (on /verify-email). */
    object InvalidInput : CardsRelaySignInError()

    companion object {
        /** The sign-in error behind [ex], or null when it is not a CardsRelay refusal the screens explain. */
        fun of(ex: Throwable): CardsRelaySignInError? {
            val error = (ex as? CTXSpendException)?.let { CardsRelayApiError.of(it) } ?: return null
            return when (error.code) {
                CardsRelayApiError.CODE_INVALID -> CodeInvalid(error.attemptsLeft?.coerceAtLeast(0))
                CardsRelayApiError.CODE_EXPIRED -> CodeExpired
                CardsRelayApiError.TOO_MANY_ATTEMPTS -> TooManyAttempts(RetryWait.of(error.retryAfterSeconds))
                CardsRelayApiError.RATE_LIMITED -> RateLimited(RetryWait.of(error.retryAfterSeconds))
                CardsRelayApiError.VALIDATION_ERROR -> InvalidInput
                else -> if (error.isTemporary) TemporarilyUnavailable else null
            }
        }
    }
}

/** How long to wait before trying again: [seconds], shown as seconds under a minute, else as whole minutes. */
data class RetryWait(val seconds: Int) {
    val inMinutes: Boolean get() = seconds >= 60

    /** The number to show: seconds, or minutes rounded up so the wait shown is never too short. */
    val amount: Int get() = if (inMinutes) (seconds - 1) / 60 + 1 else seconds

    companion object {
        /** Null for a missing or non-positive `retryAfter`. */
        fun of(retryAfterSeconds: Int?): RetryWait? = retryAfterSeconds?.takeIf { it > 0 }?.let { RetryWait(it) }
    }
}
