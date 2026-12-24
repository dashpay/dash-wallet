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

package de.schildbach.wallet.service.platform.sdk

import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.tokens.DashPayPaymentAddressUpdate
import org.dashj.platform.dpp.identifier.Identifier
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Outcome of an attempted Kotlin-SDK DashPay write — the Phase 3e
 * no-double-broadcast contract (`docs/kotlin-sdk-migration-plan.md`).
 *
 * Writes are real Platform state transitions, so unlike the read seams the
 * caller may NOT blindly fall back to dashj on failure: re-broadcasting a
 * state transition that in fact landed would create a duplicate document.
 * The three cases partition every possible outcome:
 *
 * - [Broadcast] — the SDK confirmed the state transition. The caller must
 *   NOT run the dashj broadcast; it performs its post-broadcast bookkeeping
 *   (database rows, keychains, listeners) instead.
 * - [NotBroadcast] — the SDK path DEFINITIVELY did not submit anything
 *   (flag off, preflight failure, or a pre-broadcast validation error).
 *   Falling back to the unchanged dashj path is safe.
 * - [Ambiguous] — the SDK attempt failed in a way that cannot be proven
 *   pre-broadcast (network error, timeout, internal error, …: the
 *   transition MAY have been submitted). The caller must surface this as an
 *   error — exactly the way the dashj path surfaces its own broadcast
 *   failures — and must NOT retry via dashj in the same call.
 */
sealed class SdkWriteResult<out T> {
    data class Broadcast<T>(val value: T) : SdkWriteResult<T>()
    data class NotBroadcast(val reason: String, val cause: Throwable? = null) : SdkWriteResult<Nothing>()
    data class Ambiguous(val cause: Throwable) : SdkWriteResult<Nothing>()
}

/**
 * The result of an SDK submission a wallet wipe cancelled
 * ([de.schildbach.wallet.payments.FundingSelectionLock.withSharedSubmission]). Cancelled before
 * it was submitted, nothing went out: [SdkWriteResult.NotBroadcast]. Cancelled after, it may
 * have: [SdkWriteResult.Ambiguous] carrying a
 * [de.schildbach.wallet.payments.WalletWipedDuringSubmissionException], a
 * PaymentSubmissionPendingException, so a caller that rethrows the cause reports it as "may have
 * been sent", and it is never a cancellation, which would read as "nothing happened".
 */
internal fun wipeCancelledWriteResult(
    operation: String,
    txIdHex: String?,
    cause: de.schildbach.wallet.payments.WalletWipedCancellationException,
    submitted: Boolean
): SdkWriteResult<Nothing> = if (!submitted) {
    SdkWriteResult.NotBroadcast("$operation: a wallet wipe cancelled it before it was submitted", cause)
} else {
    LoggerFactory.getLogger(SdkWriteResult::class.java).error(
        "SDK {}: a wallet wipe cancelled it after submission{}; the outcome is unknown and it is NOT retried",
        operation,
        txIdHex?.let { " ($it)" } ?: ""
    )
    SdkWriteResult.Ambiguous(de.schildbach.wallet.payments.WalletWipedDuringSubmissionException(txIdHex, cause))
}

/**
 * The no-double-broadcast decision table for a throwable raised by the
 * SDK's native write call itself (preflight failures never reach here —
 * they are [SdkWriteResult.NotBroadcast] by construction).
 *
 * Definitively pre-broadcast — input/state validation the FFI performs
 * before building or submitting a state transition:
 * - [DashSdkError.InvalidParameter], [DashSdkError.InvalidState],
 *   [DashSdkError.NotFound], [DashSdkError.NotImplemented],
 *   [DashSdkError.PlatformWallet.InvalidHandle];
 * - plus the two platform-wallet codes the SDK documents as definitive
 *   non-execution with reservations released
 *   ([DashSdkError.PlatformWallet.ShieldedBroadcastFailed],
 *   [DashSdkError.PlatformWallet.ShieldedNoRecordedAnchor]) — shielded-op
 *   codes that shouldn't appear on a document transition, classified
 *   correctly in case they ever do.
 * - [DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded] (also when wrapped):
 *   the Platform → Shielded shield's input set cannot cover the amount plus input 0's
 *   fee reserve, raised before anything is built.
 *
 * Also definitively pre-broadcast, message-matched because the SDK exposes no
 * typed error for them: the shielded BUILD-INPUT refusals (exit-denomination
 * membership, denomination-vs-metered-fee, address decode/network, note-value
 * overflow) — see the rules at the bottom of the table for why the match is on
 * the specific refusals and not on the "Shielded build error" family.
 *
 * NOTE [DashSdkError.isRetryable] is deliberately NOT consulted: it means
 * "retrying can plausibly succeed" (true for NetworkError/Timeout), which
 * is exactly the opposite of proof that nothing was submitted.
 *
 * Everything else is [SdkWriteResult.Ambiguous] — including
 * [DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed] /
 * [DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed], which the SDK
 * itself documents as "may already be on chain, do NOT retry", and
 * deliberately including cases that are *probably* pre-broadcast but not
 * provably so:
 * - [DashSdkError.NetworkError] / [DashSdkError.Timeout] — the connection
 *   may have dropped after the transition was submitted;
 * - [DashSdkError.SerializationError] — response parsing after a
 *   successful submit also raises this;
 * - [DashSdkError.CryptoError] — usually signing (pre-broadcast) but also
 *   raised by post-submit proof verification;
 * - [DashSdkError.ProtocolError] / [DashSdkError.DriveInternalError] /
 *   [DashSdkError.InternalError] / wallet-operation and generic errors /
 *   any non-SDK throwable — no way to know which side of the submit they
 *   occurred on.
 *
 * Kept as a top-level pure function so the table is unit-testable on the
 * host JVM without any native or Android dependency.
 */
/**
 * [classifyBroadcastFailure] reasons for the two PRE-BROADCAST funding
 * shortfalls that are retryable with a smaller amount (nothing submitted,
 * selection released). Named so retry logic — e.g. a MAX top-up's one-shot
 * fee-adjusted retry — matches the classifier's own verdict instead of
 * re-matching raw engine messages that differ per build path.
 */
internal const val REASON_PRE_BROADCAST_BUILD_SHORTFALL =
    "pre-broadcast build failure (insufficient funds / coin selection)"
internal const val REASON_PRE_BROADCAST_ASSET_LOCK_SELECTION =
    "pre-broadcast asset-lock coin-selection failure"
/**
 * [classifyBroadcastFailure] reason for an asset-lock transaction that could
 * not be SIGNED (typically the seed was unreadable because the device was
 * locked: "mnemonic resolver failed with code 3"). Nothing was built, so
 * nothing was submitted; retryable once the signer is available again.
 */
internal const val REASON_PRE_BROADCAST_ASSET_LOCK_SIGNING =
    "pre-broadcast asset-lock signing failure"

/**
 * [classifyBroadcastFailure] reason for
 * [DashSdkError.PlatformWallet.IdentityFundingBelowMinimum], and the reason the
 * identity registration paths give when their own check against Rust's
 * `fundingMinimumCredits` (SDK 5.2.0-int05 `NewIdentityKeySet`) refuses first:
 * the funding is below what the new identity's keys need at the network's
 * protocol version. Nothing new was sent: a fresh registration built no asset
 * lock, and a resume withheld its relay (the lock stays tracked). Retrying as
 * it is cannot help.
 */
internal const val REASON_IDENTITY_FUNDING_BELOW_MINIMUM =
    "pre-broadcast: the identity funding is below what the new identity's keys need"

/** True for [REASON_IDENTITY_FUNDING_BELOW_MINIMUM]. */
fun isIdentityFundingBelowMinimumReason(reason: String?): Boolean = reason == REASON_IDENTITY_FUNDING_BELOW_MINIMUM

/**
 * [classifyBroadcastFailure] reason for
 * [DashSdkError.PlatformWallet.ShieldedIdentityDebitPending]: an EARLIER identity-funded
 * shield (Type 21) is still unresolved, so the SDK neither built nor broadcast this one.
 * Nothing was submitted; the same request works once shielded sync has reconciled the
 * earlier debit.
 */
internal const val REASON_SHIELDED_IDENTITY_DEBIT_PENDING =
    "pre-broadcast: an earlier identity shield is still unresolved"

/**
 * [classifyBroadcastFailure] reason for [DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded]
 * (native code 41): a Platform → Shielded shield (Type 15) whose Platform Payment account's
 * deterministic input set cannot cover the amount plus input 0's retained fee reserve. Raised
 * while fetching the input nonces, before anything is built — nothing was broadcast. The SDK
 * says to confirm a SMALLER amount, not to retry unchanged, so the UI reads it as a shortfall.
 */
internal const val REASON_PLATFORM_SHIELD_CAPACITY_EXCEEDED =
    "pre-broadcast: the platform addresses cannot cover the shield amount and fee reserve"

/**
 * [classifyBroadcastFailure] reason for [DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange]
 * (native code 79): a shielded withdrawal whose gross amount is outside the protocol range for
 * its Core fee rate. Refused before any note is reserved or anything built; another amount fits.
 */
internal const val REASON_SHIELDED_WITHDRAWAL_AMOUNT_OUT_OF_RANGE =
    "pre-broadcast: the shielded withdrawal amount is outside the protocol range"

/**
 * [classifyBroadcastFailure] reason for [DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes]
 * (native code 78): the amount needs more notes than one shielded transition can spend.
 * Refused during note selection, before any note is reserved or anything built.
 */
internal const val REASON_SHIELDED_SPEND_TOO_MANY_NOTES =
    "pre-broadcast: the amount needs more shielded notes than one transition can spend"

/**
 * [classifyBroadcastFailure] reason for [DashSdkError.PlatformWallet.ShieldedMerkleWitnessUnavailable]
 * (native code 88): no checkpoint of the local commitment tree covers a selected note yet.
 * Refused while the spend is assembled, before the proof and the broadcast, with the notes
 * released; a later shielded sync lifts it.
 */
internal const val REASON_SHIELDED_MERKLE_WITNESS_UNAVAILABLE =
    "pre-broadcast: no commitment-tree checkpoint covers a selected shielded note yet"

/**
 * [classifyBroadcastFailure] reason for [DashSdkError.PlatformWallet.ShieldedPlanChanged]: the
 * wallet's notes or the fee no longer match the plan the user confirmed. Refused before anything
 * is sent, with no note left reserved; plan again and confirm the new figures.
 */
internal const val REASON_SHIELDED_PLAN_CHANGED =
    "pre-broadcast: the confirmed shielded spend plan no longer holds"

/** Whether [t], or an error in its cause chain, is [DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded]. */
private fun isPlatformShieldCapacityExceeded(t: Throwable): Boolean {
    var cause: Throwable? = t
    var hops = 0
    while (cause != null && hops++ < 8) {
        if (cause is DashSdkError.PlatformWallet.PlatformShieldCapacityExceeded) return true
        cause = cause.cause
    }
    return false
}

/**
 * Whether [t], or an SDK error in its cause chain, is a TYPED "the submission may have
 * executed, its result is unproven" outcome: rs-sdk `StateTransitionResultUnconfirmed`
 * (dashpay/platform#5556) as [DashSdkError.StateTransitionResultUnconfirmed] (rs-sdk-ffi
 * code 11) or, through platform-wallet, [DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed]
 * (code 20), and the shielded / masternode-withdrawal siblings. Their message carries the
 * SDK's diagnostic (a node's refusal, a timeout, a consensus error) and no proof, so no
 * message match may read one as pre-broadcast or as a terminal answer.
 *
 * Not [DashSdkError.PlatformWallet.PublicContactRequestUnconfirmed]: that one refuses a NEW
 * request before signing anything, while an EARLIER one is unresolved.
 */
internal fun isSubmissionOutcomeUnconfirmed(t: Throwable): Boolean {
    var cause: Throwable? = t
    var hops = 0
    while (cause != null && hops++ < 8) {
        when (cause) {
            is DashSdkError.StateTransitionResultUnconfirmed,
            is DashSdkError.PlatformWallet.TransactionBroadcastUnconfirmed,
            is DashSdkError.PlatformWallet.ShieldedSpendUnconfirmed,
            is DashSdkError.PlatformWallet.ShieldedCreateUnconfirmed,
            is DashSdkError.PlatformWallet.ShieldedClaimUnconfirmed,
            is DashSdkError.PlatformWallet.MasternodeWithdrawalUnconfirmed -> return true
        }
        cause = cause.cause
    }
    return false
}

internal fun classifyBroadcastFailure(t: Throwable): SdkWriteResult<Nothing> = when {
    // FIRST, before any message arm: the SDK says the submission may have executed. Its
    // message embeds an arbitrary diagnostic ("Insufficient funds", "no private key stored",
    // …) that must never turn it into NotBroadcast.
    isSubmissionOutcomeUnconfirmed(t) -> SdkWriteResult.Ambiguous(t)
    // SDK 5.2.0-int05 (native code 100): refused before any asset lock was built
    // (registerWithWalletFunding), or a resume that withheld its relay with the lock still
    // tracked (resumeWithExistingAssetLock). Either way this call sent nothing, and Rust
    // classes it not retryable as it is.
    t is DashSdkError.PlatformWallet.IdentityFundingBelowMinimum ->
        SdkWriteResult.NotBroadcast(REASON_IDENTITY_FUNDING_BELOW_MINIMUM, t)
    // Raised by the Platform → Shielded shield while fetching the input nonces, before
    // building (rs-platform-wallet `map_shield_input_fetch_error`): nothing was built or
    // broadcast. Checked through the cause chain, but only after the unconfirmed arm above.
    isPlatformShieldCapacityExceeded(t) ->
        SdkWriteResult.NotBroadcast(REASON_PLATFORM_SHIELD_CAPACITY_EXCEEDED, t)
    // Typed shielded-spend refusals, all raised before any note is reserved, the proof is
    // built or anything is broadcast (rs-platform-wallet v5.2-dev, SDK 5.2.0-int01):
    // - code 79: `reserve_unspent_notes` (shielded/operations.rs:5350) runs
    //   `ensure_withdrawal_amount_in_range` (note_selection.rs:742) before reserving;
    // - code 78: `select_notes_with_fee` (note_selection.rs:534), during selection, before
    //   the reservation (operations.rs:5683 turns it into ShieldedPlanChanged for a plan);
    // - code 88: `select_recorded_spends` (operations.rs:5137) and the token pool's
    //   `spend_paths` (token_pool.rs:1253), while the spends are assembled, before the build.
    t is DashSdkError.PlatformWallet.ShieldedWithdrawalAmountOutOfRange ->
        SdkWriteResult.NotBroadcast(REASON_SHIELDED_WITHDRAWAL_AMOUNT_OUT_OF_RANGE, t)
    t is DashSdkError.PlatformWallet.ShieldedSpendTooManyNotes ->
        SdkWriteResult.NotBroadcast(REASON_SHIELDED_SPEND_TOO_MANY_NOTES, t)
    // Only a plan-bound spend raises it, always before the broadcast: when its notes are selected,
    // or when the fee is checked again before the transition is built.
    t is DashSdkError.PlatformWallet.ShieldedPlanChanged ->
        SdkWriteResult.NotBroadcast(REASON_SHIELDED_PLAN_CHANGED, t)
    t is DashSdkError.PlatformWallet.ShieldedMerkleWitnessUnavailable ->
        SdkWriteResult.NotBroadcast(REASON_SHIELDED_MERKLE_WITNESS_UNAVAILABLE, t)
    t is DashSdkError.InvalidParameter ||
        t is DashSdkError.InvalidState ||
        t is DashSdkError.NotFound ||
        t is DashSdkError.NotImplemented ||
        t is DashSdkError.PlatformWallet.InvalidHandle ||
        t is DashSdkError.PlatformWallet.ShieldedBroadcastFailed ||
        t is DashSdkError.PlatformWallet.ShieldedNoRecordedAnchor ->
        SdkWriteResult.NotBroadcast("pre-broadcast validation failure: ${t.javaClass.simpleName}", t)
    // Signing happens strictly before submission, so nothing was broadcast.
    // Surfaced as a Generic FFI error with this message (observed live on-device
    // when identity private keys weren't derived/stored after discovery);
    // message-matched until the SDK exposes a typed signing error.
    t.message?.contains("no private key stored") == true ->
        SdkWriteResult.NotBroadcast("signing failure (pre-broadcast): no private key stored", t)
    // The FFI validates the SENDER identity's key set while BUILDING a
    // contact request — strictly before signing or submission. Identities
    // without an ENCRYPTION-purpose key (every dashj-created identity, and
    // Type-20 shielded-created identities with the canonical 4-key set)
    // fail here as a Generic "Invalid identity data: Identity has no
    // enabled ECDSA_SECP256K1 encryption key" (observed live: the first
    // contact request from a shielded-created identity). Nothing was
    // broadcast → the dashj fallback is safe AND sufficient: the legacy
    // path derives DIP-15 encryption keys from the wallet seed, not from
    // identity keys. Message-matched until the SDK exposes a typed error.
    t.message?.contains("Invalid identity data") == true ->
        // MO-973: the label used to stop at "identity-key validation failure",
        // which is the CONTACT-REQUEST reading of this message (see above) —
        // and it was then reported verbatim for a DPNS name registration,
        // which needs no encryption key. The engine's own text is the only
        // thing that says WHICH invalid-identity-data this is, so carry it.
        SdkWriteResult.NotBroadcast(
            "pre-broadcast identity data rejected by the FFI — ${t.message}",
            t
        )
    // Android Keystore refused the key that signs the state transition.
    // Signing happens during transition CONSTRUCTION (dpp
    // `sign_external_with_options`, called from
    // `BatchTransition::new_document_*_transition_from_document` inside rs-sdk
    // `put_to_platform`), strictly BEFORE `transition.broadcast` — the signer
    // error propagates out before the broadcast line is reached, and no
    // post-broadcast step invokes the identity-key signer. Nothing was
    // submitted → safe dashj fallback (app-side keys, no Keystore gate).
    //
    // MO-972 taught us there are TWO gates behind this, and Android reports
    // both with the same `UserNotAuthenticatedException("User not
    // authenticated")`:
    //
    //  - `setUserAuthenticationRequired` — the ~30 s auth window. This app's
    //    current policy does NOT use it: it runs KeySecurityPolicy.DEVICE_BOUND
    //    (see DashSdkServiceImpl), whose alias has no auth gate at all. Only
    //    legacy blobs still under the old auth-gated alias carry it (below).
    //  - `setUnlockedDeviceRequired` — "the device must be unlocked right
    //    now", which the SDK stamps on every alias including the DEVICE_BOUND
    //    one. Some OEM builds deny it while KeyguardManager reports the device
    //    unlocked (HONOR PTP-N49; Google confirmed the same on Fairphone 5/6,
    //    Issue Tracker 506989112).
    //
    // The first arm is the one that fires today. dashpay/platform#4643
    // classifies the lock-gate denial SDK-side into KeystoreDeviceLockedException,
    // whose message names the alias and the KeyguardManager state at throw
    // time — so it no longer contains "User not authenticated" and would fall
    // through to the generic arms without this.
    t.message?.contains(KEYSTORE_DEVICE_LOCKED_MARKER) == true ->
        SdkWriteResult.NotBroadcast(
            "signing failure (pre-broadcast): Keystore refused the signing key because " +
                "it considers the device locked — ${t.message}",
            t
        )
    // The second arm covers AAR lines older than #4643 (denial still
    // unclassified), and the genuinely auth-gated paths that survive on an
    // install predating the DEVICE_BOUND switch: identity-key blobs still
    // wrapped under the legacy auth-gated alias, reached through
    // WalletStorage.retrievePrivateKey's migration fallback.
    //
    // The wording deliberately does not ASSERT a timeout. It used to read
    // "Keystore auth window expired"; the field log (2026-09-10, testnet
    // 12000007, HONOR PTP-N49) shows the biometric at 11:49:16 and this at
    // 11:49:17 — one second, on a policy with no window to expire. Report
    // what Keystore said, not a cause we inferred. Nor may it assert the
    // opposite ("no auth window"): a bare "User not authenticated" does not
    // say which gate or alias refused, and on the legacy alias it really is
    // the auth window.
    t.message?.contains(KEYSTORE_UNAUTHENTICATED_MARKER) == true ->
        SdkWriteResult.NotBroadcast(
            "signing failure (pre-broadcast): Keystore refused the signing key as " +
                "unauthenticated (the device's Keystore authentication or lock gate " +
                "rejected it) — ${t.message}",
            t
        )
    // TYPED funding shortfalls — checked BEFORE the message arms because
    // engine message text drifts across AAR lines while the type cannot.
    // CoreInsufficientFunds (FFI 22) is the atomic Core selection;
    // AssetLockInsufficientFunds (FFI 29) is the asset-lock coin selection
    // (asset_lock/build.rs map_builder_error promotes every builder
    // shortfall shape to it, including the zero-candidate NoUtxosAvailable).
    // Both are raised while BUILDING, strictly pre-broadcast, nothing
    // submitted and the selection released — retryable with a smaller
    // amount. The message arms below stay as the fallback for AAR lines
    // that still surface these as WalletOperation strings.
    // Raised by the identity shields (Type 21) BEFORE building: an earlier identity
    // debit is still unresolved, so this request was never built or broadcast (SDK KDoc
    // of `ShieldedIdentityDebitPending` and of `shieldedShieldFromIdentity*`).
    t is DashSdkError.PlatformWallet.ShieldedIdentityDebitPending ->
        SdkWriteResult.NotBroadcast(REASON_SHIELDED_IDENTITY_DEBIT_PENDING, t)
    // An identity whose credits cannot cover the amount plus the fee (FFI code 39). At
    // rs-platform-wallet v5.2-dev (SDK 5.2.0-int01) every source is either before any
    // submission or a definite refusal:
    // - the DPNS-purchase pre-flight against the local balance, before signing;
    // - the identity shield (Type 21) pre-flight against the proved balance, before the
    //   redrive guard is armed or anything is broadcast (its post-submit refusals still
    //   settle into ShieldedSpendUnconfirmed, Ambiguous);
    // - `promote_identity_insufficient_balance`, which the identity withdrawal, identity
    //   → addresses transfer, DPNS give-up and document-trade calls apply to Platform's
    //   `IdentityInsufficientBalanceError`. It reads `dash_sdk::Error::consensus_error`,
    //   which is None for an unconfirmed submission, so it only fires on a definite
    //   CheckTx refusal; the FFI maps an unconfirmed Sdk error to code 20 first.
    // None of these transitions is funded by an asset lock.
    t is DashSdkError.PlatformWallet.InsufficientIdentityCredits ->
        SdkWriteResult.NotBroadcast(REASON_PRE_BROADCAST_BUILD_SHORTFALL, t)
    t is DashSdkError.PlatformWallet.CoreInsufficientFunds ->
        SdkWriteResult.NotBroadcast(REASON_PRE_BROADCAST_BUILD_SHORTFALL, t)
    t is DashSdkError.PlatformWallet.AssetLockInsufficientFunds ->
        SdkWriteResult.NotBroadcast(REASON_PRE_BROADCAST_ASSET_LOCK_SELECTION, t)
    // Coin selection / insufficient funds happens during transaction BUILDING,
    // strictly before any broadcast — nothing was submitted. Surfaced as a
    // WalletOperation error carrying the reason in the message (observed live:
    // "Coin selection error: Insufficient funds: available N, required M").
    // Message-matched until the SDK exposes a typed InsufficientFunds error
    // (SDK issue to file). Retryable with a smaller amount.
    //
    // "Insufficient address balance" is dpp's `AddressNotEnoughFundsError`. The
    // Platform-address sends (withdrawal, transfer, identity top-up from addresses)
    // pick inputs from cached balances; rs-sdk `fetch_inputs_with_nonce`
    // (address_inputs.rs) re-reads each input from Platform and raises it before the
    // transition is signed. Platform raises the same error as a consensus verdict;
    // rs-sdk returns a CheckTx refusal as is (definite: nothing executes) and turns a
    // possibly accepted or result-wait verdict into StateTransitionResultUnconfirmed,
    // which the first arm keeps Ambiguous. The message names the address and the
    // balances, so the reason stays the static constant.
    t.message?.let { m ->
        m.contains("Insufficient funds") ||
            m.contains("Coin selection error") ||
            m.contains("transaction build failed") ||
            m.contains("set_funding failed") ||
            m.contains("Insufficient address balance")
    } == true ->
        SdkWriteResult.NotBroadcast(REASON_PRE_BROADCAST_BUILD_SHORTFALL, t)
    // Shielded note selection (rs-platform-wallet note_selection.rs) runs
    // strictly BEFORE proof generation or broadcast — nothing was submitted
    // and the selected notes are released. Surfaced as a WalletOperation
    // error carrying the reason in the message (observed live on a Max
    // withdraw: "shielded withdraw failed: Insufficient shielded balance:
    // available N, required M" — required = amount + the Rust-computed fee;
    // "No unspent shielded notes available" is raised on the same path).
    // Message-matched until the SDK exposes typed errors. Retryable with a
    // smaller amount.
    t.message?.let { m ->
        m.contains("Insufficient shielded balance") ||
            m.contains("No unspent shielded notes available")
    } == true ->
        SdkWriteResult.NotBroadcast("pre-broadcast shielded note-selection failure", t)
    // Asset-lock coin selection (rs-platform-wallet asset_lock/build.rs
    // `map_builder_error`) rejects the spend while BUILDING the asset-lock
    // transaction — strictly before any broadcast, nothing was submitted
    // (`BuilderError::InsufficientFunds` / a coin-selection
    // `SelectionError::InsufficientFunds` are promoted to the typed
    // `AssetLockInsufficientFunds`, which carries this message). Observed
    // live on a Max shield: "shielded fund-from-asset-lock failed: asset
    // lock coin selection is short: available N duffs, required M duffs" —
    // `required` does NOT include the L1 fee, so available == required is a
    // real shape. Message-matched until the SDK exposes typed errors.
    // Retryable with a smaller amount.
    t.message?.contains("asset lock coin selection is short") == true ->
        SdkWriteResult.NotBroadcast(REASON_PRE_BROADCAST_ASSET_LOCK_SELECTION, t)
    // The asset-lock BUILDER failed to sign its own L1 transaction — an
    // unsigned transaction cannot have been broadcast, and the builder runs
    // before every later stage, so nothing at all was submitted. Observed
    // live (MO-1099, build 37, CoinJoin shield while the phone was locked):
    // "Asset lock transaction failed: Asset lock builder failed: Transaction
    // builder error: Signing failed: mnemonic resolver failed with code 3".
    // Deliberately NOT a bare "Signing failed"/"signer failed" match: a
    // signer failure in a LATER Platform stage happens after the lock is out.
    t.message?.let { m -> m.contains("Asset lock builder failed") && m.contains("Signing failed") } == true ->
        SdkWriteResult.NotBroadcast(REASON_PRE_BROADCAST_ASSET_LOCK_SIGNING, t)
    // The SDK's SPV client wasn't running when broadcast was attempted, so the
    // tx never left the device (observed live: the interim shield pipeline
    // broadcasts via the shadow SPV, which our recovery paths stop/reset — the
    // asset-lock funding needs it started first; the caller re-starts SPV and
    // retries). Definitively pre-broadcast → retryable.
    t.message?.let { m ->
        m.contains("SPV client not started") ||
            m.contains("Transaction broadcast failed: SPV")
    } == true ->
        SdkWriteResult.NotBroadcast("pre-broadcast: SPV client not started", t)
    // A PlatformWalletError::Persistence gate (e.g. the invitation-capability
    // check: "This operation requires persistence capabilities") is raised
    // while VALIDATING the operation's preconditions — strictly before any
    // state transition is built or submitted, so nothing was spent. Surfaced
    // as a Generic/wallet-operation FFI error carrying this message (the SDK
    // exposes no typed Persistence error at 0.1.0-v41int3). Message-matched
    // until a typed error exists; retry-safe.
    t.message?.contains("requires persistence capabilities") == true ->
        SdkWriteResult.NotBroadcast("pre-broadcast: persistence-capability gate", t)
    // Shielded BUILD-INPUT validation, all raised inside
    // rs-platform-wallet's `select_notes_for_denomination`
    // (shielded/note_selection.rs) or the address decode that precedes the
    // operation — strictly before the Orchard build, the proof, and the
    // broadcast, with no note reservation taken. Surfaced as a
    // WalletOperation error whose message wraps
    // `PlatformWalletError::ShieldedBuildError` (observed live on an invite
    // claim: "shielded identity-create-from-one-time-key failed: Shielded
    // build error: denomination 30000000000 is not a member of the allowed
    // exit-denomination set […]" — a 0.3 legacy invite note against the v13
    // set). Retryable with a denomination the protocol accepts.
    //
    // NOTE the match is on the SPECIFIC refusals, deliberately NOT on the
    // "Shielded build error" prefix: `identity_create_from_one_time_key`
    // ALSO raises ShieldedBuildError AFTER a successful broadcast, when it
    // synthesizes the identity from an unexpected proof-result variant
    // (rs-platform-wallet shielded/operations.rs). Treating the whole family
    // as pre-broadcast would report an on-chain identity as never-submitted.
    t.message?.let { m ->
        m.contains("is not a member of the allowed exit-denomination set") ||
            m.contains("does not exceed the predicted identity-create fee") ||
            m.contains("invalid platform address") ||
            m.contains("not a platform address") ||
            m.contains("platform address network mismatch") ||
            m.contains("invalid core address") ||
            m.contains("core address network mismatch") ||
            m.contains("overflows u64") ||
            // A third-party shield (Type 15 / Type 21 to a recipient) whose recipient
            // this wallet's own shielded account recognizes: rs-platform-wallet
            // `resolve_shield_recipient` refuses it before building anything.
            m.contains("recipient belongs to this shielded account") ||
            // The identity shield (Type 21) could not read the identity's nonce:
            // rs-platform-wallet `shield_from_identity_to` (shielded/operations.rs)
            // raises ShieldedBuildError("fetch identity nonce: …") before building,
            // before recording the activity row and the redrive record, and before
            // the broadcast. That is the only place this text is raised.
            m.contains("fetch identity nonce")
    } == true ->
        SdkWriteResult.NotBroadcast("pre-broadcast shielded build-input validation failure", t)
    else -> SdkWriteResult.Ambiguous(t)
}

/**
 * Message markers of the Android Keystore SIGNING REFUSALS that
 * [classifyBroadcastFailure] reads as pre-broadcast (see its two Keystore
 * arms). Shared with [isKeystoreSigningRefusal] so the classifier and the
 * callers that react to a Keystore refusal can never drift apart.
 *
 * - [KEYSTORE_DEVICE_LOCKED_MARKER]: the SDK's `KeystoreDeviceLockedException`
 *   (dashpay/platform#4643) — "Keystore denied '<op>' on lock-bound alias
 *   '<alias>' as device-locked; KeyguardManager at throw time:
 *   isDeviceLocked=<bool> …", surfaced through the FFI as a Generic error
 *   carrying that text.
 * - [KEYSTORE_UNAUTHENTICATED_MARKER]: Android's raw
 *   `UserNotAuthenticatedException` on AAR lines older than #4643, or the
 *   legacy auth-gated alias.
 */
internal const val KEYSTORE_DEVICE_LOCKED_MARKER = "as device-locked"
internal const val KEYSTORE_UNAUTHENTICATED_MARKER = "User not authenticated"

/**
 * True when [t] is the Android Keystore refusing the identity signing key —
 * the same two message shapes [classifyBroadcastFailure] maps to a
 * pre-broadcast signing failure. Signing happens strictly before Platform
 * submission, but on a FUNDED write (an identity registration built from an
 * L1 asset lock) the L1 half may already be on chain when the signer refuses,
 * so callers re-check their tracked funding before trusting "nothing spent".
 */
internal fun isKeystoreSigningRefusal(t: Throwable): Boolean =
    t.message?.let {
        it.contains(KEYSTORE_DEVICE_LOCKED_MARKER) || it.contains(KEYSTORE_UNAUTHENTICATED_MARKER)
    } == true

/**
 * True when [t] is a Keystore signing refusal of the FALSE-LOCKED class: the
 * Keystore denied a lock-bound key as device-locked while `KeyguardManager`
 * reported the device UNLOCKED (the Keystore2 defect seen on HONOR/MagicOS,
 * Google Issue Tracker 506989112). The SDK's `KeystoreDeviceLockedException`
 * says so in its message (`isDeviceLocked=false` / `FALSE-LOCKED`). Unlike a
 * genuinely locked device this is retryable immediately: once the SDK has
 * recorded the defect, re-stored identity keys land under the never-lock-bound
 * alias and the next signing attempt cannot be denied.
 *
 * A bare [KEYSTORE_UNAUTHENTICATED_MARKER] carries no lock-state sample, so it
 * is never read as false-locked.
 */
internal fun isKeystoreFalseLockedRefusal(t: Throwable): Boolean {
    val message = t.message ?: return false
    return message.contains(KEYSTORE_DEVICE_LOCKED_MARKER) &&
        (message.contains("isDeviceLocked=false") || message.contains("FALSE-LOCKED"))
}

/**
 * Seam over the Kotlin SDK's wallet-bound DashPay write surface
 * ([org.dashfoundation.dashsdk.tokens.Dashpay] +
 * [org.dashfoundation.dashsdk.wallet.PlatformWalletManager]), so the
 * flag/preflight/no-double-broadcast orchestration in [SdkDashPayWrites] is
 * host-JVM unit-testable — the real calls need `libdash_sdk`.
 */
interface SdkDashPayWriteSource {
    /**
     * The SDK wallet id (lowercase hex) the app's seed is bound to, or null
     * when no wallet is bound. The Phase 3b bridge only ever binds ONE
     * wallet (the app's seed via `DashSdkService.bindAppWallet`), so a
     * manager holding anything other than exactly one wallet means the
     * bridge hasn't run (empty) or state is unexpected (>1) — both null.
     */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * True when [identityId] (32 bytes) is a managed identity of the bound
     * SDK wallet — i.e. Rust holds its slot and can derive its keys. Local
     * read, no network.
     */
    suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray): Boolean

    /**
     * Broadcast a DashPay contact request from [senderIdentityId] to
     * [recipientIdentityId] (32 bytes each), signed Rust-side with the
     * manager's signer + mnemonic resolver. Returns only on confirmed
     * broadcast; throws otherwise.
     */
    suspend fun sendContactRequest(
        walletIdHex: String,
        senderIdentityId: ByteArray,
        recipientIdentityId: ByteArray
    )

    /**
     * Broadcast a DashPay profile create ([doCreate]) or update for
     * [identityId], signed Rust-side. Returns only on confirmed broadcast;
     * throws otherwise.
     *
     * [avatarBytes] is the RAW avatar image: the SDK computes the document's
     * `avatarHash` (SHA-256) and `avatarFingerprint` (perceptual) from it
     * Rust-side — it does not accept the app's precomputed pair. Null when the
     * profile carries no avatar (or the bytes could not be fetched, in which
     * case the caller must not route an avatar-bearing profile here).
     *
     * [shieldedAddress] is what the write does with the profile's published
     * `shieldedAddress`: Edit Profile passes [DashPayPaymentAddressUpdate.Keep]
     * (the SDK merges onto the on-Platform document, so the published address
     * stays); the automatic publish passes [DashPayPaymentAddressUpdate.Set].
     * The core and platform payment addresses are always kept.
     *
     * Returns the SDK's profile JSON for the written document (same shape as
     * `Dashpay.getProfile`), or null when the SDK returned none.
     */
    suspend fun createOrUpdateProfile(
        walletIdHex: String,
        identityId: ByteArray,
        displayName: String?,
        publicMessage: String?,
        avatarUrl: String?,
        avatarBytes: ByteArray?,
        doCreate: Boolean,
        shieldedAddress: DashPayPaymentAddressUpdate
    ): String?

    /**
     * FEE-LEDGER read: [identityIdBase58]'s current Platform credit balance
     * ([fetchIdentityCreditBalance]: an unknown identity throws, null only when
     * the SDK returns no number). Diagnostics only — callers
     * bound it and ignore failures (see [IdentityFeeLedger]).
     */
    suspend fun identityCreditBalance(identityIdBase58: String): Long?
}

/** Production [SdkDashPayWriteSource]: boots the SDK on demand. */
internal class DashSdkDashPayWriteSource(
    private val service: DashSdkService
) : SdkDashPayWriteSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
        service.ensureStarted()
        return checkNotNull(service.walletManagerOrNull()) {
            "SDK wallet manager missing after ensureStarted()"
        }
    }

    private fun wallet(
        manager: org.dashfoundation.dashsdk.wallet.PlatformWalletManager,
        walletIdHex: String
    ): org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet =
        checkNotNull(manager.wallets.value[walletIdHex]) { "SDK wallet not loaded" }

    override suspend fun boundWalletIdOrNull(): String? =
        manager().wallets.value.keys.singleOrNull()

    override suspend fun isIdentityManaged(walletIdHex: String, identityId: ByteArray): Boolean {
        val manager = manager()
        // syncState is a local managed-identity snapshot read; null means
        // the identity is not managed by this wallet.
        return wallet(manager, walletIdHex).dashpay.syncState(identityId) != null
    }

    override suspend fun sendContactRequest(
        walletIdHex: String,
        senderIdentityId: ByteArray,
        recipientIdentityId: ByteArray
    ) {
        val manager = manager()
        wallet(manager, walletIdHex).dashpay.sendContactRequest(
            senderIdentityId = senderIdentityId,
            recipientIdentityId = recipientIdentityId,
            signerHandle = manager.signerHandle,
            coreSignerHandle = manager.mnemonicResolverHandle
        ).close() // the wallet app reconciles from Platform; the native handle is not needed
    }

    override suspend fun createOrUpdateProfile(
        walletIdHex: String,
        identityId: ByteArray,
        displayName: String?,
        publicMessage: String?,
        avatarUrl: String?,
        avatarBytes: ByteArray?,
        doCreate: Boolean,
        shieldedAddress: DashPayPaymentAddressUpdate
    ): String? {
        val manager = manager()
        return wallet(manager, walletIdHex).dashpay.createOrUpdateProfile(
            identityId = identityId,
            displayName = displayName,
            publicMessage = publicMessage,
            avatarUrl = avatarUrl,
            avatarBytes = avatarBytes,
            doCreate = doCreate,
            signerHandle = manager.signerHandle,
            corePaymentAddress = DashPayPaymentAddressUpdate.Keep,
            platformPaymentAddress = DashPayPaymentAddressUpdate.Keep,
            shieldedAddress = shieldedAddress
        )
    }

    override suspend fun identityCreditBalance(identityIdBase58: String): Long? =
        fetchIdentityCreditBalance(service, identityIdBase58)
}

/**
 * Phase 3e facade: routes the wallet's DashPay WRITES — send contact
 * request and create/update profile — to the Dash Platform Kotlin SDK
 * behind the runtime flag [DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES]
 * (default OFF).
 *
 * ## Key-derivation parity (the Phase 3e Task A gate)
 *
 * Verdict: CONDITIONAL PARITY. dashj registers identity authentication
 * key `i` at `m/9'/coin'/5'/0'/0'/0'/i'` (ECDSA secp256k1, hardened;
 * dashj-core 22.0.3 `DerivationPathFactory.blockchainIdentityECDSADerivationPath`
 * + `BlockchainIdentity.privateKeyAtIndex`, verified from bytecode). The
 * SDK derives `m/9'/coin'/5'/0'(auth)/0'(ECDSA)/identity_index'/key_index'`
 * (rust-dashcore @647fa98 `key-wallet/src/dip9.rs` +
 * `rs-platform-wallet/.../identity_handle.rs`). For `identity_index = 0` —
 * the only identity chain dashj ever creates — the trees coincide, so the
 * SDK CAN derive and sign with the keys of a dashj-registered identity,
 * PROVIDED the identity has been discovered/managed by the SDK wallet
 * (Rust maps on-chain key id → key_index positionally, matching dashj's
 * keyId == chain index registration).
 *
 * ## Contract (differs from the read seams — writes must not double-fire)
 *
 * Every write returns an [SdkWriteResult]:
 * - [SdkWriteResult.NotBroadcast] whenever the SDK path was not or could
 *   not have been used — flag off, SDK bootstrap failure, app wallet not
 *   bound ([DashSdkService.bindAppWallet] has not run), our identity not
 *   managed by the SDK wallet, unsupported inputs, or a provably
 *   pre-broadcast validation error. The call site then runs its existing
 *   dashj path unchanged.
 * - [SdkWriteResult.Broadcast] on confirmed broadcast — the call site
 *   skips the dashj broadcast and reconciles its local state from
 *   Platform.
 * - [SdkWriteResult.Ambiguous] when the failed attempt cannot be proven
 *   pre-broadcast ([classifyBroadcastFailure]) — the call site must throw,
 *   like a dashj broadcast failure, and never auto-retry via dashj.
 *
 * Flag off (the default) leaves the dashj path byte-for-byte intact apart
 * from one local DataStore flag read per write; the flag is re-read every
 * call.
 *
 * ## Preconditions (established by the Phase 3f binder)
 *
 * The preflight requires the app wallet bound to the SDK AND our identity
 * managed by it — both are wired by [SdkWalletBinder] (platform-sync start
 * + the broadcast call sites), which is itself gated on the same flags. If
 * the binder has not completed yet (or failed), every write short-circuits
 * to [SdkWriteResult.NotBroadcast] and dashj behavior is unchanged.
 *
 * ## Known gaps (deliberate, documented for Phase 3f)
 *
 * - Profile writes ([createOrUpdateProfile], [publishShieldedAddress]) have
 *   no dashj path and ignore the flag: a [SdkWriteResult.NotBroadcast] fails
 *   the save. The SDK computes the avatar digests only from the RAW avatar
 *   bytes; `UpdateProfileWorker` fetches them from the avatar URL, and
 *   Edit Profile refuses a changed avatar URL whose bytes it could not read.
 * - Contact requests embed a DIP-15 friendship xpub + accountReference
 *   chosen by the SENDING stack. dashj reads both back from the broadcast
 *   document, but dashj's DIP-15 derivation matching the SDK's has NOT
 *   been verified the way DIP-13 has — until it is, enabling this flag on
 *   a wallet whose L1 is still dashj risks watching the wrong friendship
 *   addresses. Verify before flipping the flag in production.
 *
 * Routed call sites:
 * - [de.schildbach.wallet.service.platform.PlatformDocumentBroadcastService.sendContactRequest]
 * - [de.schildbach.wallet.service.platform.PlatformDocumentBroadcastService.broadcastUpdatedProfile]
 *
 * ## Accepting a contact request (Phase 3g — verified covered, no extra seam)
 *
 * In this app ACCEPTING an incoming contact request IS the reciprocal
 * [sendContactRequest]: every accept entry point (NotificationsFragment
 * `onAcceptRequest`, ContactsFragment, DashPayUserActivity, SendCoinsFragment)
 * funnels through `DashPayViewModel.sendContactRequest` →
 * `SendContactRequestOperation`/`SendContactRequestWorker` → the routed
 * `PlatformDocumentBroadcastService.sendContactRequest(toUserId = requester)`.
 * There is no separate dashj "accept" broadcast, so this facade already
 * routes the accept write. The SDK's dedicated
 * `Dashpay.acceptContactRequest` / `acceptIncomingRequest` is deliberately
 * NOT used:
 * - it needs the incoming request present in the SDK wallet's LOCAL contact
 *   state (it returns false / not-found otherwise), which this app does not
 *   keep in sync — the app's contact source of truth is its own Room DB fed
 *   by dashj reads;
 * - its extra Rust-side bookkeeping (external-account registration for the
 *   new friendship) would duplicate — and could diverge from — the app's
 *   dashj DIP-15 keychains (`PlatformSyncService.checkAndAddReceivedRequest`
 *   for the incoming half, `finalizeSentContactRequest` for the reciprocal
 *   half);
 * - the Platform document it broadcasts is the same reciprocal
 *   `contactRequest` that [sendContactRequest] sends.
 * Direction-dependent bookkeeping (the sending-to-requester DIP-15 keychain
 * and the incoming DB row) is handled by the sync path when the incoming
 * request arrives, independent of which stack broadcasts the reciprocal.
 */
@Singleton
class SdkDashPayWrites internal constructor(
    private val source: SdkDashPayWriteSource,
    private val dashPayConfig: DashPayConfig,
    /**
     * The DashPay ENCRYPTION/DECRYPTION key retrofit for identities
     * registered before the six-key registration change (keyIds 0..3 only).
     * Null in host-JVM tests, which leaves the write path byte-for-byte as it
     * was before the retrofit existed.
     */
    private val dashPayKeys: SdkDashPayKeyProvisioning? = null
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        dashPayConfig: DashPayConfig,
        dashPayKeys: SdkDashPayKeyProvisioning
    ) : this(
        source = DashSdkDashPayWriteSource(sdkService),
        dashPayConfig = dashPayConfig,
        dashPayKeys = dashPayKeys
    )

    /**
     * SDK-path replacement for the broadcast step of
     * `PlatformBroadcastService.sendContactRequest` (dashj:
     * `platform.contactRequests.create`). [ownUserId] / [toUserId] are
     * base58 identity ids; the caller has already authenticated the user.
     *
     * This is the one write whose FFI demands an enabled ECDSA_SECP256K1
     * ENCRYPTION key on the SENDING identity (the DIP-15 ECDH root), so it
     * also carries the [SdkDashPayKeyProvisioning] retrofit preflight — see
     * [dashPayEncryptionKeyPreflight].
     */
    suspend fun sendContactRequest(ownUserId: String, toUserId: String): SdkWriteResult<Unit> {
        val recipient = identityBytesOrNull(toUserId)
            ?: return SdkWriteResult.NotBroadcast("malformed recipient identity id")
        return runWrite(
            ownUserId,
            "sendContactRequest",
            feeStep = IdentityFeeStep.CONTACT_REQUEST,
            extraPreflight = { walletId, ownId -> dashPayEncryptionKeyPreflight(walletId, ownId) }
        ) { walletId, ownId ->
            source.sendContactRequest(walletId, ownId, recipient)
        }
    }

    /**
     * Contact-request-only preflight: does the SENDING identity have the
     * DIP-15 ECDH root (an enabled ECDSA_SECP256K1 ENCRYPTION key)?
     *
     * Returns null to proceed, or a [SdkWriteResult.NotBroadcast] reason that
     * short-circuits this write to the unchanged dashj fallback.
     *
     * Identities registered before the six-key registration change carry only
     * keyIds 0..3, so the FFI would raise "Invalid identity data: Identity has
     * no enabled ECDSA_SECP256K1 encryption key" while BUILDING the request —
     * already classified [SdkWriteResult.NotBroadcast] by
     * [classifyBroadcastFailure]. Rather than take that same failure forever,
     * we detect it up front (a local SDK Room read of the identity's key rows)
     * and kick off the one-time [SdkDashPayKeyProvisioning] retrofit in the
     * BACKGROUND. This request is not blocked and not made slower by the
     * on-chain `IdentityUpdate`: it falls back to dashj exactly as it does
     * today, and the NEXT contact request routes through the SDK.
     *
     * Placement rationale: this is the only DashPay write that needs the key
     * (profile writes do not), and by sitting behind [runWrite]'s existing
     * gates the retrofit can only ever spend credits on a wallet that has
     * `USE_KOTLIN_SDK_DASHPAY_WRITES` enabled, is bound to the SDK, has a
     * managed identity, and is actually trying to add a contact.
     *
     * Fail-open: any detection failure — and [DashPayKeyState.UNKNOWN], which
     * includes every identity whose key layout is not the canonical 0..3 set —
     * proceeds with the write, i.e. pre-retrofit behaviour.
     */
    private suspend fun dashPayEncryptionKeyPreflight(walletIdHex: String, ownId: ByteArray): String? {
        val provisioning = dashPayKeys ?: return null
        return try {
            when (provisioning.state(walletIdHex, ownId)) {
                DashPayKeyState.PRESENT, DashPayKeyState.UNKNOWN -> null
                DashPayKeyState.MISSING -> {
                    val started = provisioning.requestProvisioning(walletIdHex, ownId)
                    "identity has no DashPay ENCRYPTION key; " +
                        if (started) {
                            "provisioning it in the background"
                        } else {
                            "provisioning already in flight or exhausted"
                        }
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("DashPay encryption-key preflight failed; continuing with the write", t)
            null
        }
    }

    /**
     * The profile write of `PlatformBroadcastService.broadcastUpdatedProfile` (Edit Profile),
     * its only write path: there is no dashj fallback, so it is not gated on
     * [DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES], and a [SdkWriteResult.NotBroadcast] fails
     * the save.
     *
     * [avatarBytes] is the raw avatar image: the SDK computes `avatarHash` and
     * `avatarFingerprint` from it Rust-side and takes no precomputed pair. Without it an update
     * whose [avatarUrl] is unchanged keeps the stored hashes; the caller must not send a
     * changed [avatarUrl] without it (the SDK refuses that before signing, but with an untyped
     * error this facade classifies as [SdkWriteResult.Ambiguous]).
     *
     * Keeps the profile's published shielded, core and platform payment addresses
     * ([DashPayPaymentAddressUpdate.Keep]).
     *
     * @return [SdkWriteResult.Broadcast] carrying the SDK's JSON of the merged profile as
     *   written (see [SdkProfileMapping.writtenProfileFromJson]; null when it returned none).
     */
    suspend fun createOrUpdateProfile(
        ownUserId: String,
        displayName: String?,
        publicMessage: String?,
        avatarUrl: String?,
        avatarBytes: ByteArray?,
        doCreate: Boolean
    ): SdkWriteResult<String?> = runWrite(
        ownUserId,
        "createOrUpdateProfile",
        feeStep = IdentityFeeStep.PROFILE,
        gateOnWritesFlag = false
    ) { walletId, ownId ->
        source.createOrUpdateProfile(
            walletId, ownId, displayName, publicMessage, avatarUrl, avatarBytes, doCreate,
            DashPayPaymentAddressUpdate.Keep
        )
    }

    /**
     * The automatic publish of the identity's shielded address (MO-1243): one profile write
     * that sets `shieldedAddress` to [shieldedAddress] and changes nothing else. It sends no
     * displayName, publicMessage, avatarUrl or avatar bytes, so the SDK's overlay keeps the
     * document's current values, including ones another device wrote after the caller's read,
     * and keeps the core and platform payment addresses. [doCreate] creates the profile
     * document when the identity has none, with the shielded address alone (enough for the
     * contract's `minProperties`).
     *
     * Not gated on [DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES]: this write has no dashj
     * path. Its caller gates
     * it on the shielded flag. A [SdkWriteResult.NotBroadcast] here means nothing was
     * submitted; there is no fallback.
     *
     * The caller must hold [de.schildbach.wallet.service.platform.DashPayProfileWriteLock]
     * across its read, this write and its reconcile.
     *
     * @return [SdkWriteResult.Broadcast] carrying the SDK's profile JSON of the written
     *   document (null when it returned none).
     */
    suspend fun publishShieldedAddress(
        ownUserId: String,
        doCreate: Boolean,
        shieldedAddress: ByteArray
    ): SdkWriteResult<String?> = runWrite(
        ownUserId,
        "publishShieldedAddress",
        feeStep = IdentityFeeStep.PROFILE,
        gateOnWritesFlag = false
    ) { walletId, ownId ->
        source.createOrUpdateProfile(
            walletId, ownId, null, null, null, null, doCreate,
            DashPayPaymentAddressUpdate.Set(shieldedAddress.copyOf())
        )
    }

    /**
     * Shared orchestration: flag check → preflight (wallet bound, identity
     * managed; every failure here is definitively pre-broadcast) → the one
     * native broadcast attempt, classified by [classifyBroadcastFailure].
     *
     * [extraPreflight] is an optional per-operation gate that runs LAST in the
     * preflight (so it can rely on the bound wallet id and the managed
     * identity). Returning a non-null reason short-circuits to
     * [SdkWriteResult.NotBroadcast] — i.e. the unchanged dashj path — without
     * submitting anything.
     *
     * [feeStep] names the write for the log-only [IdentityFeeLedger]: one
     * bounded best-effort balance read right before the broadcast and one
     * after it (skipped when the attempt was provably pre-broadcast). The
     * reads never affect the returned result.
     *
     * [gateOnWritesFlag] false skips the [DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES] check,
     * for a write that has no dashj path ([createOrUpdateProfile], [publishShieldedAddress]);
     * the logs then do not claim a dashj fallback.
     */
    private suspend fun <T> runWrite(
        ownUserId: String,
        operation: String,
        feeStep: IdentityFeeStep,
        gateOnWritesFlag: Boolean = true,
        extraPreflight: suspend (walletIdHex: String, ownIdentityId: ByteArray) -> String? = { _, _ -> null },
        block: suspend (walletIdHex: String, ownIdentityId: ByteArray) -> T
    ): SdkWriteResult<T> {
        if (gateOnWritesFlag && !isEnabled()) return SdkWriteResult.NotBroadcast("flag off")
        val fallback = if (gateOnWritesFlag) "; falling back to dashj" else "; no fallback"
        fun preflightRefused(reason: String, cause: Throwable?) =
            notBroadcast(operation, reason, cause, dashjFallback = gateOnWritesFlag)
        val ownId = identityBytesOrNull(ownUserId)
            ?: return SdkWriteResult.NotBroadcast("malformed own identity id")

        // Preflight — nothing has been submitted if any of this fails.
        val walletId = try {
            source.boundWalletIdOrNull()
                ?: return preflightRefused("app wallet not bound to the SDK", null)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return preflightRefused("SDK bootstrap/bind lookup failed", t)
        }
        try {
            if (!source.isIdentityManaged(walletId, ownId)) {
                return preflightRefused("identity not managed by the SDK wallet", null)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return preflightRefused("identity-managed preflight failed", t)
        }
        extraPreflight(walletId, ownId)?.let { return preflightRefused(it, null) }

        val balanceBefore = IdentityFeeLedger.readBalanceOrNull(feeStep, ownUserId) {
            source.identityCreditBalance(ownUserId)
        }

        // The single broadcast attempt.
        val result: SdkWriteResult<T> = try {
            SdkWriteResult.Broadcast(block(walletId, ownId))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val classified = classifyBroadcastFailure(t)
            when (classified) {
                is SdkWriteResult.NotBroadcast ->
                    log.warn("SDK {} rejected pre-broadcast{}", operation, fallback, t)
                is SdkWriteResult.Ambiguous ->
                    log.error(
                        "SDK {} failed with an outcome that may already be broadcast; " +
                            "surfacing the error WITHOUT retrying",
                        operation,
                        t
                    )
                is SdkWriteResult.Broadcast -> Unit // unreachable
            }
            classified
        }
        if (result !is SdkWriteResult.NotBroadcast) {
            val balanceAfter = IdentityFeeLedger.readBalanceOrNull(feeStep, ownUserId) {
                source.identityCreditBalance(ownUserId)
            }
            IdentityFeeLedger.record(
                step = feeStep,
                identityIdBase58 = ownUserId,
                start = balanceBefore,
                after = balanceAfter,
                status = if (result is SdkWriteResult.Broadcast) "BROADCAST" else "AMBIGUOUS"
            )
        }
        return result
    }

    private fun notBroadcast(
        operation: String,
        reason: String,
        cause: Throwable?,
        dashjFallback: Boolean
    ): SdkWriteResult.NotBroadcast {
        if (dashjFallback) {
            log.info("SDK {} not attempted ({}); using dashj", operation, reason, cause)
        } else {
            log.warn("SDK {} not attempted ({}); nothing submitted, no fallback", operation, reason, cause)
        }
        return SdkWriteResult.NotBroadcast(reason, cause)
    }

    private fun identityBytesOrNull(base58: String): ByteArray? = try {
        Identifier.from(base58).toBuffer()
    } catch (e: Exception) {
        null
    }

    private suspend fun isEnabled(): Boolean = try {
        dashPayConfig.get(DashPayConfig.USE_KOTLIN_SDK_DASHPAY_WRITES) == true
    } catch (e: Exception) {
        log.warn("failed to read USE_KOTLIN_SDK_DASHPAY_WRITES; keeping dashj path", e)
        false
    }

    companion object {
        private val log = LoggerFactory.getLogger(SdkDashPayWrites::class.java)
    }
}
