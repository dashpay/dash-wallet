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

import kotlinx.coroutines.flow.Flow
import org.dash.wallet.common.money.Dash

/**
 * A fee for one exact send. [exact] false = an estimate or an upper bound, shown as "~".
 *
 * @property withdrawalCoreFee for a withdrawal to Core (Shielded, Platform or Identity → Core),
 *   the part of [fee] that is the asset unlock's Core fee DPP takes out of the withdrawn amount
 *   under the protocol version this estimate read (`withdrawalCoreFeeCredits`: zero before v14),
 *   withdrawn on top of the amount. The confirm step records it and the send checks it is still
 *   the live one. Null for every other pair.
 */
data class FeeEstimate(val fee: Dash, val exact: Boolean, val withdrawalCoreFee: Dash? = null)

/** [ExternalSendService.resolveIdentity] for the confirm step. Never carries the id. */
sealed class IdentityResolution {
    /** The identity exists on Platform; [username] is its DPNS name when one could be read. */
    data class Found(val username: String?) : IdentityResolution() {
        override fun toString(): String = "Found(<redacted>)"
    }

    /** Platform answered that no such identity exists. */
    object NotFound : IdentityResolution()

    /** The lookup failed (network, SDK not ready): unknown, never "not found". */
    object Unknown : IdentityResolution()
}

/** Why a send provably did not spend anything. The UI maps each to its own string; no SDK text. */
enum class NotSentReason {
    INSUFFICIENT_FUNDS,

    /** The engine/pool is not caught up yet (L1 funding gate closed, shielded runtime not ready). */
    NOT_SYNCED,

    /** The signer could not sign (device locked / Keystore refused); the same send works after unlock. */
    SIGNER_LOCKED,

    /** The pair is not supported ([externalSendSupport]) or the feature is off. */
    NOT_SUPPORTED,

    /** An earlier payment's outcome is still unknown and its inputs cannot be kept out of this one. */
    PAYMENT_STILL_CONFIRMING,

    /** Another external send is already running. */
    IN_PROGRESS,

    /**
     * A Max (whole-balance) send: the spendable balance is no longer what the user confirmed
     * (funds arrived or left meanwhile), so nothing was sent; review and confirm again.
     */
    BALANCE_CHANGED,

    /**
     * A contact payment: the contact's payment address turned out paid, or being paid, before
     * this payment could claim it (`ContactAddressAlreadyPaidException`). Nothing was sent; the
     * screen resolves the contact's next address and the user confirms again.
     */
    CONTACT_ADDRESS_USED,

    /**
     * Core → own identity: an earlier top-up of that identity was left unfinished, and the
     * top-up's resume gate completed IT (its own amount) instead. This request was not
     * executed; sending again tops up the requested amount.
     */
    EARLIER_TOP_UP_COMPLETED,

    /**
     * Core → identity: the top-up would have built a NEW asset lock below Platform's top-up
     * minimum ([CORE_MIN_IDENTITY_TOP_UP_DUFFS]) and refused it before building anything
     * ([BELOW_IDENTITY_TOP_UP_MINIMUM_REASON]). The amount pages show it as the amount being
     * below that minimum, not as an outcome.
     */
    BELOW_TOP_UP_MINIMUM,

    /** Shielded → Shielded to the wallet's own Shielded address: not a payment, refused. */
    OWN_SHIELDED_ADDRESS,

    /**
     * A Shielded-source Max: the notes it spends cost more than the single-note fee the confirm
     * sheet showed, so the confirmed amount cannot be sent; nothing was broadcast. No lower
     * amount is offered: the wallet cannot price the notes a smaller send would select (nor know
     * that it fits the transition's action limit), so the user enters a smaller amount.
     */
    MAX_FEE_CHANGED,

    /** Anything else refused before submission (including the wallet changing under the send). */
    GENERIC
}

/** The outcome of [ExternalSendService.send]. */
sealed class ExternalSendResult {
    /** Submitted. [txIdOrNull] is the Core txid when the route reports one. */
    data class Sent(val txIdOrNull: String?) : ExternalSendResult()

    /** Provably nothing was spent; the user may retry. */
    data class NotSent(val reason: NotSentReason) : ExternalSendResult()

    /** The outcome is unknown: terminal "may have gone through", NEVER a retry. */
    object MayHaveGoneThrough : ExternalSendResult()

    /**
     * Core → Shielded only: the L1 asset lock went out but the shield transition to the
     * recipient provably did not. The wallet's pending-shield sweep completes it from the
     * tracked lock to the recipient the SDK recorded when it built the lock, i.e. this
     * payee. Terminal; no retry (sending again would pay twice).
     */
    object InterruptedCompletesAutomatically : ExternalSendResult()

    /**
     * Internal transfer Core → own Shielded only ([InternalTransferService]): the L1 asset lock
     * went out and the wallet's pending-shield sweep finishes the shield to the user's own
     * shielded balance ([ShieldFromWalletOutcome.SHIELD_PENDING_RETRY]). Funds are not lost
     * and nothing must be sent again. Terminal; no retry.
     */
    object CompletesAutomatically : ExternalSendResult()
}

/**
 * Advanced-mode "External Send" (MO-1121): send from one of the four balances
 * ([SendBalance]) to an external destination ([SendDestination]) under the support
 * matrix [externalSendSupport]. Basic mode does not use this.
 *
 * Every send needs the cutover committed (the SDK owns L1); shielded legs also need
 * `USE_KOTLIN_SDK_SHIELDED`. Both are read error-preserving: unreadable = refused.
 * Nothing amount-, address- or identity-derived is logged.
 */
interface ExternalSendService {
    /**
     * Live spendable balance of [source]; null = unknown (never [Dash.ZERO] for
     * unknown). Shielded is only known while the pool is READY and not stale after a
     * spend; Identity is null when the user has no identity. Never throws.
     */
    fun observeBalance(source: SendBalance): Flow<Dash?>

    /**
     * Whether the user has a registered identity (the IDENTITY source and the
     * `hasIdentity` input of [externalSendSupport]); null = could not tell.
     */
    fun observeHasIdentity(): Flow<Boolean?>

    /**
     * The SDK wallet bound right now, read WITHOUT suspending (null = none, or unknown). The
     * confirm step captures it into the request and [send] refuses unless the same wallet is
     * still bound at every check and right before each write.
     */
    fun currentWalletIdOrNull(): String?

    /** Whether this wallet manages the identity; null = could not tell (fail closed). */
    suspend fun isOwnIdentity(identityIdBase58: String): Boolean?

    /** Identity lookup for the confirm step (AC8). Never logs the id. */
    suspend fun resolveIdentity(identityIdBase58: String): IdentityResolution

    /**
     * Whether a Core → Identity send to [identityIdBase58] would now build a new top-up asset
     * lock, and so needs at least [CORE_MIN_IDENTITY_TOP_UP_DUFFS] ([coreTopUpMinimumAmount]),
     * or resume an earlier unresolved one (any amount). [CoreTopUpRoute.UNKNOWN] when it cannot
     * be told; the send then decides. The amount pages' preflight, off the main thread; never
     * throws (except cancellation). See [SdkTransparentTopUp.coreTopUpRoute].
     */
    suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute

    /**
     * Fee for a send from [source] into a [destinationKind] balance ([balanceKindOf] of the
     * destination), or null when it cannot be known before the send (never fabricated). [isMax]:
     * the send is the pair's Max, which for Core → Core spends every coin a payment can spend
     * and so reserves their whole fee. Platform and Identity sources get the iOS wallet's
     * approximate figures (never exact: Rust meters the real fee at execution), except Identity →
     * Shielded / Identity, which have none (null).
     */
    suspend fun estimateFee(source: SendBalance, destinationKind: SendBalance, isMax: Boolean = false): FeeEstimate?

    /**
     * The Max amount, or null when unknown: for Core → Core the whole spendable balance,
     * GROSS of the fee (the recipient receives it minus the [estimateFee] reserve); for every
     * other pair the amount the recipient receives (balance minus the fee paid on top; for
     * Shielded → Core that fee includes the asset unlock's Core fee DPP carves out under the live
     * protocol version, [FeeEstimate.withdrawalCoreFee], and the gross is capped at 500 DASH).
     * [destinationKind] is [balanceKindOf] of the destination. For the pairs where
     * [maxBoundsAmount] holds it is also the largest amount the send accepts.
     */
    suspend fun maxSendable(source: SendBalance, destinationKind: SendBalance): Dash?

    /**
     * Send [amount] from [source] to [destination]. The caller has ALREADY
     * authenticated (PIN/biometric) for this send and passes exactly what the user
     * confirmed, including [expectedWalletIdHex] ([currentWalletIdOrNull] at confirmation).
     * The implementation refuses unless that wallet is the bound one, and re-checks it
     * right before each native call (a change or null → NotSent, nothing submitted),
     * enforces [externalSendSupport] itself, and runs exactly one attempt. A Shielded-source
     * [isMax] send whose notes cost more than the confirmed fee is never retried with less: the
     * provably pre-broadcast shortfall returns [NotSentReason.MAX_FEE_CHANGED], and no lower
     * amount is offered. A Core → Core [isMax] send confirms the gross
     * max-sendable [amount] and pays the recipient exactly `amount − coreMaxFee`, the fee the
     * confirm sheet took out of it ([estimateFee]), as an ordinary payment (never a drain, so
     * never more); it runs only while the max-sendable balance still equals [amount]
     * ([NotSentReason.BALANCE_CHANGED] otherwise) and is refused without [coreMaxFee]. Every
     * other send ignores [coreMaxFee]. The recipient of a Core → Shielded send
     * receives [amount]; the shield pool fee is paid on top.
     *
     * Shielded legs block for a ~30s proof: run this on an application-scoped owner so
     * leaving the screen does not cancel it.
     *
     * Core → Platform: the payee receives [amount]; the lock carries a Platform-fee margin on
     * top, whose unused part lands on the wallet's own Platform address. Its recipients are
     * persisted before the SDK call ([PendingPlatformFunding]); while an earlier one is still
     * pending a new Core → Platform send is [NotSentReason.PAYMENT_STILL_CONFIRMING]. A record
     * whose resume got Platform's unauthenticated already-consumed answer is kept as
     * completion unconfirmed and no longer blocks it.
     *
     * Platform / Identity / Shielded → Core: from protocol 14 DPP takes the Core fee of the
     * asset unlock out of the withdrawn amount, so [amount] plus that fee
     * (`withdrawalCoreFeeCredits` of the live version, zero before 14) is withdrawn and the
     * recipient receives exactly [amount], an [isMax] send included. [confirmedWithdrawalCoreFee] is the
     * Core fee the user confirmed under ([withdrawalCoreFee] / [FeeEstimate.withdrawalCoreFee]):
     * a send to Core from Platform, Identity or Shielded is refused before anything is selected
     * or signed when it is null, when the live protocol version is unknown, or when the live
     * fee differs from it (the protocol changed since confirmation); the gross withdrawal is
     * built from that checked fee. Every other send ignores it. Platform → Core is a partial withdrawal from
     * the wallet's Platform addresses (the inputs are selected here, never above an address's
     * balance), the Platform fee out of what the fee-paying address keeps. Outside the
     * withdrawal bounds a Platform / Identity → Core send is refused before anything is signed.
     * Platform / Identity → Shielded: a shield of [amount] to the third-party Orchard address,
     * fees on top; the wallet's own shielded address is refused (nothing submitted).
     */
    suspend fun send(
        source: SendBalance,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean,
        expectedWalletIdHex: String?,
        coreMaxFee: Dash? = null,
        confirmedWithdrawalCoreFee: Dash? = null
    ): ExternalSendResult

    /**
     * The asset unlock's Core fee DPP takes out of a withdrawal to Core under the live protocol
     * version (zero before v14, `withdrawalCoreFeeCredits`), or null when the version is unknown.
     * The confirm step of a Platform / Identity → Core send records it as
     * [send]'s `confirmedWithdrawalCoreFee` (a Shielded → Core send records
     * [FeeEstimate.withdrawalCoreFee], the figure its sheet shows). Never throws.
     */
    suspend fun withdrawalCoreFee(): Dash?

    /**
     * Finish an interrupted Core → Platform send: when a [PendingPlatformFunding] of the bound
     * wallet has a built lock that is not Consumed, resume it with EXACTLY its persisted
     * recipients (`resumeFundFromAssetLockExternal`), so the original payee is paid. The record
     * is cleared once the lock is consumed (by this resume or earlier, as the SDK proves).
     * Platform's unauthenticated already-consumed answer moves it, kept, to completion
     * unconfirmed: not resumed automatically again and not blocking a new send.
     * Attempts are capped per process. Never throws (except cancellation); returns the number
     * of fundings completed by this call (0 or 1).
     */
    suspend fun resumePendingPlatformFunding(): Int
}
