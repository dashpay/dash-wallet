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

package de.schildbach.wallet.ui.more.connections.sign

import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.SecurityLevel

/**
 * The SDK's part of `dashpay://sign`: every check that needs Platform knowledge, the signature and
 * the broadcast. Nothing here is decided in Kotlin; the app owns the link, clock, storage and UI.
 */
interface AppTransitionSigner {
    /** Checks and describes [transition]. Signs and broadcasts nothing. @throws AppTransitionException */
    suspend fun review(transition: ByteArray): TransitionReview

    /** What [transition] says, without any check. Throws when it cannot be decoded. */
    suspend fun read(transition: ByteArray): TransitionContent

    /**
     * Signs [transition] as [reviewed]. Fails with [AppTransitionException.KeyChanged] when another
     * key would sign, and with [AppTransitionException.Invalid] when [transition] is not what the
     * review described. Does not broadcast. @throws AppTransitionException
     */
    suspend fun sign(transition: ByteArray, reviewed: TransitionReview): SignedTransition

    /**
     * Broadcasts exactly [signedBytes] and waits for the result. [mayHaveBeenSent] is true when an
     * earlier copy could have reached a node, so a "duplicate" answer proves nothing by itself.
     * Anything thrown leaves the result unknown: a failure that sent nothing is [SubmitOutcome.NotSent],
     * which includes [walletId] no longer being the bound wallet.
     */
    suspend fun submit(walletId: String, signedBytes: ByteArray, mayHaveBeenSent: Boolean): SubmitOutcome
}

class TransitionContent(
    val transition: ParsedStateTransition,
    /** The identity's own keys that [transition] disables or changes, which it names only by id. */
    val namedKeys: List<IdentityPubkey> = emptyList()
)

class TransitionReview(
    /** The SDK's id of the wallet that holds the key. Nothing is signed or sent with another one. */
    val walletId: String,
    /** Base58 id of the identity that signs. */
    val identityId: String,
    val transition: ParsedStateTransition,
    /** The SDK's hash of the transition it described. Handed back to sign it, never computed again. */
    val hash: ByteArray,
    val key: ReviewedKey,
    /** The identity's own keys that [transition] disables or changes, which it names only by id. */
    val namedKeys: List<IdentityPubkey> = emptyList()
)

data class ReviewedKey(
    val id: Int,
    val purpose: KeyPurpose,
    val securityLevel: SecurityLevel
)

class SignedTransition(val bytes: ByteArray, val transactionId: String)

sealed class SubmitOutcome {
    object Confirmed : SubmitOutcome()

    /** It may have reached a node; the result is unknown. */
    object Pending : SubmitOutcome()

    /** No node took it: it never left the device, or a node turned it away. Sending it again is safe. */
    object NotSent : SubmitOutcome()
    object Stale : SubmitOutcome()
    object InsufficientCredits : SubmitOutcome()
    data class Rejected(val message: String) : SubmitOutcome()
}

sealed class AppTransitionException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Unsupported(cause: Throwable? = null) : AppTransitionException("Unsupported transition", cause)
    class Invalid(cause: Throwable? = null) : AppTransitionException("Invalid transition", cause)

    /** The transition's identity is not in this wallet. */
    class NotHeld(val identityId: String, cause: Throwable? = null) :
        AppTransitionException("Identity not held", cause)

    /** [identityId], when known, is held here but has no key that may sign this. */
    class NoEligibleKey(val identityId: String? = null, cause: Throwable? = null) :
        AppTransitionException("No eligible key", cause)
    class KeyChanged(cause: Throwable? = null) : AppTransitionException("The signing key changed", cause)

    /** Another wallet is bound than the one that was reviewed. */
    class WalletChanged : AppTransitionException("The wallet changed")

    /** The key did not sign: its private key is missing, or a prompt was cancelled. */
    class SigningFailed(cause: Throwable? = null) : AppTransitionException("The key did not sign", cause)

    /** Platform could not be read, or the wallet is not ready; trying again can work. */
    class Unavailable(cause: Throwable? = null) : AppTransitionException("Platform is unavailable", cause)
}
