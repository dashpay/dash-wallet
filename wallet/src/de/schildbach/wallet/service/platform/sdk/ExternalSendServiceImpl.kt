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

import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.payments.FundingSelectionLock
import org.dash.wallet.common.services.SendEngineNotSyncedException
import de.schildbach.wallet.payments.SendNotSdkRoutableException
import de.schildbach.wallet.payments.SendSignerLockedException
import de.schildbach.wallet.payments.PendingPaymentFundingGate
import de.schildbach.wallet.payments.SubmissionMark
import de.schildbach.wallet.payments.isCompleteTxFailure
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import de.schildbach.wallet.ui.shielded.assetLockMaxFeeReserve
import de.schildbach.wallet.ui.shielded.shieldedMaxFeeAdjustment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.bitcoinj.core.Utils
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.services.InsufficientFundsException
import org.dash.wallet.common.services.PaymentStillConfirmingException
import org.dash.wallet.common.services.PaymentSubmissionPendingException
import org.dash.wallet.common.services.SendPaymentService
import org.dash.wallet.common.services.WalletSession
import org.dash.wallet.common.util.readRetryDelayMs
import org.dash.wallet.common.util.retryReadErrors
import org.dashfoundation.dashsdk.credits.FundingInput
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.wallet.TrackedAssetLock
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

// ── Pure helpers ──────────────────────────────────────────────────────

/**
 * What the external send logs for a failure: the class names of [t] and its causes (and a
 * [DashSdkError.PlatformWallet.Generic]'s native code), never a message or a stack trace —
 * SDK messages embed recipient addresses, identity ids and amounts.
 */
internal fun safeErrorSummary(t: Throwable?): String {
    if (t == null) return "none"
    val names = buildList {
        var current: Throwable? = t
        while (current != null && size < 4) {
            val name = current.javaClass.simpleName.ifEmpty { current.javaClass.name }
            val code = (current as? DashSdkError.PlatformWallet.Generic)?.nativeCode
            add(if (code != null) "$name(code $code)" else name)
            current = current.cause?.takeIf { it !== current }
        }
    }
    return names.joinToString(" <- ")
}

/**
 * The [NotSentReason] for a [SdkWriteResult.NotBroadcast] — the reason text and the
 * cause chain are matched against the named reasons the sibling services emit, so the
 * UI never sees SDK text. Unmatched → [NotSentReason.GENERIC].
 */
internal fun notSentReasonFor(result: SdkWriteResult.NotBroadcast): NotSentReason {
    val texts = buildList {
        add(result.reason)
        var t: Throwable? = result.cause
        var depth = 0
        while (t != null && depth < 10) {
            t.message?.let(::add)
            t = t.cause
            depth++
        }
    }
    fun any(vararg needles: String) = texts.any { text -> needles.any { text.contains(it) } }
    return when {
        // The top-up's own refusal, matched exactly (it carries no cause).
        result.reason == BELOW_IDENTITY_TOP_UP_MINIMUM_REASON -> NotSentReason.BELOW_TOP_UP_MINIMUM
        any(L1_PENDING_PAYMENT_UNPROTECTED_REASON, REASON_SHIELDED_IDENTITY_DEBIT_PENDING) ->
            NotSentReason.PAYMENT_STILL_CONFIRMING
        any(L1_SIGNER_LOCKED_REASON, REASON_PRE_BROADCAST_ASSET_LOCK_SIGNING) -> NotSentReason.SIGNER_LOCKED
        any(
            L1_FUNDING_GATE_CLOSED_REASON,
            "shielded runtime not ready",
            "L1 sync not running",
            REASON_SHIELDED_MERKLE_WITNESS_UNAVAILABLE
        ) -> NotSentReason.NOT_SYNCED
        any(
            REASON_PRE_BROADCAST_BUILD_SHORTFALL,
            REASON_PRE_BROADCAST_ASSET_LOCK_SELECTION,
            REASON_PLATFORM_SHIELD_CAPACITY_EXCEEDED,
            "Insufficient shielded balance",
            "asset lock coin selection is short",
            "does not cover the shield pool fee"
        ) -> NotSentReason.INSUFFICIENT_FUNDS
        result.reason == "flag off" || any("L1 shadow flag off") -> NotSentReason.NOT_SUPPORTED
        any(REASON_OWN_SHIELDED_RECIPIENT) -> NotSentReason.OWN_SHIELDED_ADDRESS
        else -> NotSentReason.GENERIC
    }
}

/**
 * Classify a failure THROWN by the Core send ([SendPaymentService.sendCoins],
 * post-cutover the SDK route): only the typed refusals the send path raises strictly
 * before broadcasting are [ExternalSendResult.NotSent]; a submission-pending failure and
 * anything unknown is [ExternalSendResult.MayHaveGoneThrough].
 *
 * Every [IllegalStateException] / [IllegalArgumentException] on that path is a
 * pre-broadcast refusal: `sdkSendNotAttemptedException` (NotBroadcast with no fallback),
 * the wiped-wallet `ensureStillOwned` refusal and a foreign [WalletSession]. The
 * ambiguous SDK outcome is a [PaymentSubmissionPendingException], checked first.
 */
internal fun classifyCoreSendThrowable(e: Exception): ExternalSendResult = when (e) {
    is PaymentSubmissionPendingException -> ExternalSendResult.MayHaveGoneThrough
    is PaymentStillConfirmingException ->
        ExternalSendResult.NotSent(NotSentReason.PAYMENT_STILL_CONFIRMING)
    is SendEngineNotSyncedException -> ExternalSendResult.NotSent(NotSentReason.NOT_SYNCED)
    is SendSignerLockedException -> ExternalSendResult.NotSent(NotSentReason.SIGNER_LOCKED)
    is SendNotSdkRoutableException -> ExternalSendResult.NotSent(NotSentReason.NOT_SUPPORTED)
    is InsufficientFundsException -> ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS)
    is org.bitcoinj.core.InsufficientMoneyException ->
        ExternalSendResult.NotSent(NotSentReason.INSUFFICIENT_FUNDS)
    is IllegalStateException, is IllegalArgumentException -> ExternalSendResult.NotSent(NotSentReason.GENERIC)
    else -> if (isCompleteTxFailure(e)) {
        ExternalSendResult.NotSent(NotSentReason.GENERIC)
    } else {
        ExternalSendResult.MayHaveGoneThrough
    }
}

/**
 * The balance, in credits, a Platform → Identity top-up ([ExternalSendSource.platformTopUpIdentity],
 * [ExternalSendSource.platformTopUpExternalIdentity]) leaves unspent on its fee payer.
 *
 * The top-up (`IdentityTopUpFromAddressesTransition`) always carries the fee strategy
 * `DeductFromInput(0)`: the input whose address sorts FIRST pays the fee out of what that address
 * KEEPS, and Platform rejects the transition when that remainder cannot cover the fee actually
 * charged. The consensus minimum (`identity_topup_base_cost` 500 000 + 500 000 per input) is no
 * bound on that charge: execution meters the real processing and storage cost, which the wallet
 * cannot compute, and the SDK exposes no top-up fee estimate or preflight. So the reserve is the
 * SDK's own reserve for the address withdrawal at the most inputs a transition may carry:
 * `address_credit_withdrawal` 400 000 000 + 500 000 × [PLATFORM_MAX_ADDRESS_INPUTS] (0.00408 DASH).
 * A withdrawal performs the same per-input address writes as a top-up and queues a withdrawal
 * document on top, and its measured charge (about 0.00104 DASH, platform#5830) is a quarter of
 * its reserve, so this errs high: it only lowers the Max.
 */
internal const val PLATFORM_TOP_UP_FEE_RESERVE_CREDITS = 400_000_000L + 500_000L * 16

/**
 * The approximate fee, in credits, the confirm sheet shows for a Platform → Platform transfer
 * (0.001 DASH): the iOS wallet's figure, which its executor states as the conservative maximum
 * of an address-to-address transfer. Display only (Rust meters the real fee at execution); the
 * send never reads it.
 */
internal const val PLATFORM_TO_PLATFORM_FEE_ESTIMATE_CREDITS = 100_000_000L

/**
 * The approximate fee, in credits, the confirm sheet shows for a Platform → Identity top-up:
 * the iOS wallet's `observedTopUpTransitionFeeCredits`, the fee observed for an
 * `IdentityTopUpFromAddressesTransition`. Display only (Rust meters the real fee at execution;
 * the Max keeps the larger [PLATFORM_TOP_UP_FEE_RESERVE_CREDITS]); the send never reads it.
 */
internal const val PLATFORM_TO_IDENTITY_FEE_ESTIMATE_CREDITS = 41_500_000L

/**
 * The approximate Platform fee, in credits, of an Identity → Core withdrawal: DPP's
 * `credit_withdrawal` minimum fee (`STATE_TRANSITION_MIN_FEES_VERSION1`), the iOS wallet's
 * figure, which it calls a lower bound. The confirm sheet shows it plus
 * [withdrawalCoreFeeCredits], the asset unlock's Core fee the send withdraws on top of the
 * amount. Display only (Rust meters the real fee at execution).
 */
internal const val IDENTITY_TO_CORE_FEE_ESTIMATE_CREDITS = 400_000_000L

/**
 * The approximate fee, in credits, the confirm sheet shows for an Identity → Platform-address
 * transfer: DPP's `credit_transfer_to_addresses` minimum fee (500 000,
 * `STATE_TRANSITION_MIN_FEES_VERSION1`) plus one [PLATFORM_ADDRESS_OUTPUT_COST_CREDITS], as the
 * iOS wallet shows it (a minimum). Display only (Rust meters the real fee at execution).
 */
internal const val IDENTITY_TO_PLATFORM_FEE_ESTIMATE_CREDITS = 500_000L + PLATFORM_ADDRESS_OUTPUT_COST_CREDITS

/**
 * DPP's `min_identity_funding_amount` (dpp state-transition versions v1–v2): a top-up from
 * addresses must spend at least this many credits in total, or DPP rejects it.
 */
internal const val PLATFORM_MIN_IDENTITY_FUNDING_CREDITS = 200_000L

/** The DIP-17 Platform payment account a Platform → Core withdrawal spends from. */
internal const val PLATFORM_WITHDRAW_ACCOUNT_INDEX = 0

/** DPP's `min_withdrawal_amount` (rs-platform-version system limits v2–v4), in credits, before the Core fee. */
internal const val PLATFORM_MIN_WITHDRAWAL_AMOUNT_CREDITS = 1_000_000L

/**
 * The smallest Platform → Core withdrawal, in credits, at [WithdrawalCoreFeeRate]:
 * [PLATFORM_MIN_WITHDRAWAL_AMOUNT_CREDITS] plus the Core fee of the asset unlock, which from
 * protocol version 14 is carved out of the withdrawn amount (rs-dpp
 * `min_withdrawal_amount_with_core_fee`: [ASSET_UNLOCK_TX_SIZE_BYTES] × the rate × 1000 credits
 * per duff; 28 360 000 credits at 144 duffs/byte). The SDK exposes no reader for it, and DPP
 * would reject a smaller withdrawal only while validating the signed transition, so
 * [ExternalSendService.send] refuses it before anything is selected or signed. It bounds the
 * GROSS withdrawal ([coreWithdrawalCreditsOrNull]): the recipient's amount plus
 * [withdrawalCoreFeeCredits]. Throws [IllegalStateException] when the rate is unreadable.
 */
internal fun platformMinWithdrawalCredits(): Long = PLATFORM_MIN_WITHDRAWAL_AMOUNT_CREDITS + withdrawalCoreFeeCredits()

/** The largest Platform → Core withdrawal, in credits (`max_withdrawal_amount`, 500 DASH, system limits v1–v4). */
internal const val PLATFORM_MAX_WITHDRAWAL_CREDITS = 50_000_000_000_000L

/**
 * The gross amount, in credits, a Platform-address or identity withdrawal paying the recipient
 * exactly [recipientCredits] must withdraw: [recipientCredits] + [withdrawalCoreFeeCredits]
 * (DPP carves the Core fee out of the withdrawn amount). Null when that sum overflows or falls
 * outside DPP's [platformMinWithdrawalCredits]..[PLATFORM_MAX_WITHDRAWAL_CREDITS], which bound
 * the gross amount.
 */
internal fun coreWithdrawalCreditsOrNull(recipientCredits: Long): Long? {
    val gross = try {
        Math.addExact(recipientCredits, withdrawalCoreFeeCredits())
    } catch (e: ArithmeticException) {
        return null
    }
    return gross.takeIf { it in platformMinWithdrawalCredits()..PLATFORM_MAX_WITHDRAWAL_CREDITS }
}

/** DPP's `max_address_inputs` (dpp state-transition versions v2–v4): at most this many inputs per transition. */
internal const val PLATFORM_MAX_ADDRESS_INPUTS = 16

/** Unsigned lexicographic order of 20-byte address hashes: the order of rs-dpp's `PlatformAddress` (P2PKH). */
private val ADDRESS_HASH_ORDER = Comparator<FundingInput> { a, b ->
    val x = a.hash
    val y = b.hash
    for (i in 0 until minOf(x.size, y.size)) {
        val c = (x[i].toInt() and 0xff) - (y[i].toInt() and 0xff)
        if (c != 0) return@Comparator c
    }
    x.size - y.size
}

/**
 * Inputs for a partial Platform → Core withdrawal (`withdrawCredits` with explicit inputs) or
 * a Platform → Identity top-up (the same `DeductFromInput(0)` fee rule, the same per-input
 * minimum and input cap) that take EXACTLY [targetCredits] in total, or null when the addresses
 * cannot cover it.
 *
 * The SDK charges the Platform transition fee to the input whose address sorts FIRST
 * (`DeductFromInput(0)` over the inputs ordered by address), out of what that address KEEPS.
 * So the chosen set's first-sorting input (the fee payer) keeps at least [feeReserveCredits]
 * of its balance; every other input may be drawn in full. No input ever takes more than its
 * address's balance, every input takes at least [minInputCredits] (DPP rejects the whole
 * transition otherwise), only P2PKH addresses (the only kind the wallet signs) are used, and
 * at most [maxInputs] inputs are chosen. Of the feasible sets the one with the fewest inputs
 * (the fee grows with the input count) is returned, the fee payer first.
 */
internal fun selectPlatformWithdrawalInputs(
    candidates: List<FundingInput>,
    targetCredits: Long,
    feeReserveCredits: Long,
    minInputCredits: Long,
    maxInputs: Int = PLATFORM_MAX_ADDRESS_INPUTS
): List<FundingInput>? {
    if (targetCredits <= 0 || feeReserveCredits < 0 || maxInputs < 1) return null
    val min = maxOf(minInputCredits, 1L)
    val usable = candidates
        .filter { it.addressType == 0 && it.hash.size == 20 && it.credits >= min }
        .sortedWith(ADDRESS_HASH_ORDER)
    var best: List<FundingInput>? = null
    for ((index, payer) in usable.withIndex()) {
        val payerCap = payer.credits - feeReserveCredits
        if (payerCap < min) continue
        // Only addresses sorting AFTER the payer may join it: otherwise one of them would pay.
        val others = usable.subList(index + 1, usable.size).sortedByDescending { it.credits }
        val maxOthers = minOf(maxInputs - 1, others.size)
        for (count in 0..maxOthers) {
            if (best != null && count + 1 >= best.size) break
            val picked = others.take(count)
            val lowest = try {
                Math.multiplyExact(min, (count + 1).toLong())
            } catch (e: ArithmeticException) {
                break
            }
            val highest = picked.fold(payerCap) { acc, input -> saturatingAdd(acc, input.credits) }
            if (targetCredits < lowest) break
            if (targetCredits > highest) continue
            // Every input starts at the minimum; the rest is drawn from the others first
            // (in full if need be), then from the payer, which never exceeds payerCap.
            var extra = targetCredits - lowest
            val inputs = picked.map { input ->
                val add = minOf(extra, input.credits - min)
                extra -= add
                FundingInput(input.addressType, input.hash.copyOf(), min + add)
            }
            best = listOf(FundingInput(payer.addressType, payer.hash.copyOf(), min + extra)) + inputs
            break
        }
    }
    return best
}

/**
 * The largest total, in credits, [selectPlatformWithdrawalInputs] can select from [candidates]
 * under the same rules (P2PKH, every input at least [minInputCredits], at most [maxInputs]
 * inputs, the first-sorting input keeping [feeReserveCredits]); null when no input can pay
 * the fee. For each possible fee payer it is the payer's balance less the reserve plus the
 * [maxInputs] − 1 largest balances sorting after it, drawn in full.
 */
internal fun maxPlatformWithdrawalCredits(
    candidates: List<FundingInput>,
    feeReserveCredits: Long,
    minInputCredits: Long,
    maxInputs: Int = PLATFORM_MAX_ADDRESS_INPUTS
): Long? {
    if (feeReserveCredits < 0 || maxInputs < 1) return null
    val min = maxOf(minInputCredits, 1L)
    val usable = candidates
        .filter { it.addressType == 0 && it.hash.size == 20 && it.credits >= min }
        .sortedWith(ADDRESS_HASH_ORDER)
    var best: Long? = null
    for ((index, payer) in usable.withIndex()) {
        val payerCap = payer.credits - feeReserveCredits
        if (payerCap < min) continue
        val total = usable.subList(index + 1, usable.size)
            .map { it.credits }
            .sortedDescending()
            .take(maxInputs - 1)
            .fold(payerCap, ::saturatingAdd)
        if (best == null || total > best) best = total
    }
    return best
}

/**
 * The Platform → Identity Max, in duffs: the largest top-up [maxPlatformWithdrawalCredits]
 * allows with the fee payer keeping [PLATFORM_TOP_UP_FEE_RESERVE_CREDITS], rounded down to whole
 * duffs. Null when it is below [PLATFORM_MIN_IDENTITY_FUNDING_CREDITS] or
 * [selectPlatformWithdrawalInputs] would not take it (so the send accepts exactly this).
 */
internal fun platformToIdentityMaxDuffs(candidates: List<FundingInput>, minInputCredits: Long): Long? {
    val gross = maxPlatformWithdrawalCredits(candidates, PLATFORM_TOP_UP_FEE_RESERVE_CREDITS, minInputCredits)
        ?: return null
    val duffs = gross / CREDITS_PER_DUFF
    val credits = duffs * CREDITS_PER_DUFF
    if (credits < PLATFORM_MIN_IDENTITY_FUNDING_CREDITS) return null
    return duffs.takeIf {
        selectPlatformWithdrawalInputs(candidates, credits, PLATFORM_TOP_UP_FEE_RESERVE_CREDITS, minInputCredits) != null
    }
}

/**
 * The Platform → Core Max, in duffs the RECIPIENT receives: the largest gross withdrawal
 * [maxPlatformWithdrawalCredits] allows (capped at [PLATFORM_MAX_WITHDRAWAL_CREDITS]) less
 * the Core fee DPP carves out of it ([withdrawalCoreFeeCredits]), rounded down to whole
 * duffs. Null when it is below DPP's minimum withdrawal or [selectPlatformWithdrawalInputs]
 * would not take it (so the send path accepts exactly what this allows).
 */
internal fun platformToCoreMaxDuffs(
    candidates: List<FundingInput>,
    feeReserveCredits: Long,
    minInputCredits: Long
): Long? {
    val gross = maxPlatformWithdrawalCredits(candidates, feeReserveCredits, minInputCredits)
        ?.coerceAtMost(PLATFORM_MAX_WITHDRAWAL_CREDITS)
        ?: return null
    val recipientDuffs = (gross - withdrawalCoreFeeCredits()).takeIf { it > 0 }?.div(CREDITS_PER_DUFF) ?: return null
    val sendGross = coreWithdrawalCreditsOrNull(recipientDuffs * CREDITS_PER_DUFF) ?: return null
    return recipientDuffs.takeIf {
        selectPlatformWithdrawalInputs(candidates, sendGross, feeReserveCredits, minInputCredits) != null
    }
}

private fun saturatingAdd(a: Long, b: Long): Long = try {
    Math.addExact(a, b)
} catch (e: ArithmeticException) {
    Long.MAX_VALUE
}

/**
 * The pool fee, in duffs, a Core → Shielded asset lock pays on top of what the recipient
 * receives: Rust derives `shield_amount = lock_value − pool_fee` with
 * `pool_fee = compute_minimum_shielded_fee(2) + asset_lock_base_cost`
 * (rs-platform-wallet `fund_from_asset_lock.rs`), both versioned consensus constants — so
 * for a given protocol version it does not depend on the request. [shieldFeeCredits] is the
 * SDK's 2-action shield fee ([ShieldedFeeKind.TRANSFER], `FeeKind.TransferOrShield`), rounded
 * UP to whole duffs, so a lock of `amount + poolFee` pays the recipient at least `amount`
 * (exactly, or less than one duff more).
 */
internal fun shieldPoolFeeDuffs(shieldFeeCredits: Long): Long =
    Math.addExact(ceilCreditsToDuffs(shieldFeeCredits), ShieldedBalanceServiceImpl.ASSET_LOCK_BASE_COST_DUFFS)

/**
 * The [retryReadErrors] `onError` for an external-send observation: logs that [what] is
 * unreadable (so unknown) and when it is re-read ([retryDelayMs] of the attempt).
 */
internal fun logReadRetry(
    what: String,
    retryDelayMs: (Long) -> Long = ::readRetryDelayMs
): (Exception, Long) -> Unit = { cause, attempt ->
    retryLog.warn("external send: {} unreadable; unknown, retrying in {} ms ({})", what, retryDelayMs(attempt), safeErrorSummary(cause))
}

/**
 * The Core balance a payment can spend, from [pooledDuffs] (the SDK's pooled `ALL_SPENDABLE`
 * sum, [CutoverUiDataService.sdkMaxSendable]); null unless the cutover is [committed] and the
 * pooled figure is known. Never the frozen dashj balance, and never the wallet-wide total when
 * the pooled read fails: that total counts CoinJoin coins a payment cannot spend, so a Max or
 * an amount limit taken from it would offer more than the send can pay.
 */
internal fun coreMaxSendableDuffsOrNull(committed: Boolean?, pooledDuffs: Long?): Long? =
    if (committed == true) pooledDuffs else null

/**
 * The least fee any Core payment pays, in duffs: one coin in and the payee out, with no change
 * ([sendAllFeeDuffs] of one coin, `10 + 148 + 34` bytes). The engine's coin selection tries a
 * change-free match first, so a payment of exactly the pooled balance less this fee can be
 * built from one coin. A fixed Core → Core amount must leave at least this much of the pooled
 * balance: no larger amount can ever be paid. It is a lower bound, not a quote: an amount
 * below it that needs more coins, or change, can still be refused by the SDK before broadcast.
 */
internal val CORE_PAYMENT_LEAST_FEE_DUFFS: Long = sendAllFeeDuffs(1)

/**
 * The largest fixed Core → Core amount the screen accepts out of [pooledDuffs]: the pooled
 * balance less [CORE_PAYMENT_LEAST_FEE_DUFFS], never below zero. Null when the balance is.
 */
internal fun coreToCoreAmountCeilingDuffs(pooledDuffs: Long?): Long? =
    pooledDuffs?.let { (it - CORE_PAYMENT_LEAST_FEE_DUFFS).coerceAtLeast(0L) }

/**
 * The fee the confirm sheet quotes for a fixed Core → Core amount, from [allCoinsFeeDuffs], the
 * fee of spending every coin a payment can spend with change
 * ([ExternalSendSource.coreMaxFeeReserveDuffs]). No payment costs more, so it is a safe
 * estimate (it errs high) while it is at most [SEND_ALL_FEE_RESERVE_DUFFS]. Above that it can
 * overstate a small payment many times over, and no capped figure is safe either: a large
 * payment from many small coins can need more. Null then (shown as unknown, never a figure
 * below what the send may pay), and null when the count is unknown.
 */
internal fun coreTypedPaymentFeeDuffs(allCoinsFeeDuffs: Long?): Long? =
    allCoinsFeeDuffs?.takeIf { it <= SEND_ALL_FEE_RESERVE_DUFFS }

/**
 * The least amount a Core payment may pay its recipient, in duffs: the standard dust limit of
 * a P2PKH output (546 duffs, Dash Core's `GetDustThreshold` at its default dust relay fee).
 * Peers do not relay a transaction with a smaller output, so a Core → Core Max that would
 * leave the recipient less than this is not offered, and not sent.
 */
internal const val CORE_PAYMENT_DUST_LIMIT_DUFFS: Long = 546L

/**
 * The user's registered identity id from the identity record ([id] and its creation [state]),
 * null when there is none yet; an unknown creation state throws (unknown, not "none").
 */
internal fun ownRegisteredIdentity(id: String?, state: String?): String? {
    val creation = IdentityCreationState.valueOf(state ?: IdentityCreationState.NONE.name)
    return id?.takeIf { it.isNotBlank() && creation >= IdentityCreationState.IDENTITY_REGISTERED }
}

/**
 * [ownRegisteredIdentity] of the stored identity record, error-preserving: throws when it is
 * unreadable. Shared by the External Send and the internal transfer sources.
 */
internal suspend fun BlockchainIdentityConfig.ownIdentityIdOrThrow(): String? = ownRegisteredIdentity(
    getPreservingErrors(BlockchainIdentityConfig.IDENTITY_ID),
    getPreservingErrors(BlockchainIdentityConfig.CREATION_STATE)
)

/** `USE_KOTLIN_SDK_SHIELDED`, error-preserving (absent = off): throws when unreadable. */
internal suspend fun DashPayConfig.shieldedEnabledOrThrow(): Boolean =
    getPreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED) == true

/** The started SDK's wallet manager (starts the SDK first); throws when it is missing. */
internal suspend fun DashSdkService.startedWalletManager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager {
    ensureStarted()
    return checkNotNull(walletManagerOrNull()) { "SDK wallet manager missing after ensureStarted()" }
}

/** The SDK wallet bound now: the single loaded one, null when none (or not exactly one) is. */
internal suspend fun DashSdkService.boundWalletIdOrNull(): String? =
    startedWalletManager().wallets.value.keys.singleOrNull()

private val retryLog = LoggerFactory.getLogger("de.schildbach.wallet.service.platform.sdk.ExternalSendRetry")

/**
 * The SDK's AUTO-withdrawal preflight ([ExternalSendSource.platformWithdrawalPreflight]):
 * whether the account can fund any withdrawal, and the transition fee it reserves on its fee
 * payer for all of its withdrawable (≥ minimum input) addresses, in credits (0 unless
 * [canWithdraw]). DPP's minimum fee grows with the input count, so for a subset of those
 * addresses it is an upper bound.
 */
/**
 * The shielded balance a send / Max may use: the raw note-store [balance] only while the
 * runtime is READY and no shielded spend is [reconciling]; otherwise unknown (null). During a
 * reconciliation the store can still count an ambiguous spend's reserved inputs as unspent, or
 * read an intermediate balance, so neither is offered as spendable.
 */
internal fun sendableShieldedBalance(balance: Dash, status: ShieldedSyncStatus, reconciling: Boolean): Dash? =
    if (status == ShieldedSyncStatus.READY && !reconciling) balance else null

/**
 * Whether an External Send outcome may have changed one of THIS wallet's Platform-address
 * balances, so the Platform-address resync is scheduled (iOS `schedulePlatformResync`): a
 * submitted or may-have-gone-through outcome (a provably unsent one changed nothing) of
 * - a Platform source (our debit), or
 * - a credit to a known own Platform address: Core → Platform (its remainder always lands on an
 *   own address, [ExternalSendSource.ownPlatformRemainderAddress]), or a Platform destination
 *   [isOwnPlatformDestination] says is a held self-payment row
 *   ([ExternalSendSource.heldSelfPaymentAddressHashes]: the internal transfer's own-address
 *   destinations).
 *
 * A credit to any other Platform address (a third party's, or an own one pasted in by hand) is
 * left to the ordinary sync cadence: extra off-cadence scans of the payer's addresses after a
 * payment to someone else would only be a timing signal linking the payer to it.
 * [isOwnPlatformDestination] is read only for a submitted non-Core credit to a Platform address.
 */
internal fun changesPlatformBalance(
    source: SendBalance,
    destination: SendDestination,
    result: ExternalSendResult,
    isOwnPlatformDestination: () -> Boolean
): Boolean {
    val submitted = result is ExternalSendResult.Sent || result is ExternalSendResult.MayHaveGoneThrough
    if (!submitted) return false
    if (source == SendBalance.PLATFORM) return true
    if (destination !is SendDestination.Platform) return false
    return source == SendBalance.CORE || isOwnPlatformDestination()
}

internal data class PlatformWithdrawalPreflight(val canWithdraw: Boolean, val estimatedFeeCredits: Long)

// ── Source seam ───────────────────────────────────────────────────────

/**
 * Seam over everything [ExternalSendServiceImpl] touches (the SDK, the sibling send
 * services, config), so the gating / wallet-pinning / no-double-broadcast orchestration
 * is host-JVM unit-testable — the real calls need `libdash_sdk`. Raw native writes
 * THROW (classified by the caller with [classifyBroadcastFailure]); sibling-service
 * writes return their own [SdkWriteResult].
 */
internal interface ExternalSendSource {
    /** The dashj wallet session for a Core send; non-suspending (captured first). */
    fun currentCoreSession(): WalletSession?

    /** Same contract as [SdkDashPayWriteSource.boundWalletIdOrNull]. */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * The SDK wallet bound right now, WITHOUT suspending or starting the SDK (null when none,
     * or not exactly one, is loaded): what the confirm step captures.
     */
    fun currentBoundWalletIdOrNull(): String?

    /** [SdkL1SendService.cutoverCommittedOrThrow]: throws when unreadable. */
    suspend fun cutoverCommittedOrThrow(): Boolean

    /** `USE_KOTLIN_SDK_SHIELDED`, error-preserving: throws when unreadable. */
    suspend fun shieldedEnabledOrThrow(): Boolean

    /** The user's registered identity (base58), null when there is none; throws when unreadable. */
    suspend fun ownIdentityIdOrThrow(): String?

    /**
     * [ownIdentityIdOrThrow] as it changes; emits [Result.failure] on a read error and keeps
     * observing (re-subscribes with back-off), never completing on a transient failure.
     */
    fun observeOwnIdentityId(): Flow<Result<String?>>

    /** The 32-byte ids of the identities [walletIdHex] MANAGES (watched identities excluded). */
    suspend fun managedIdentityIds(walletIdHex: String): List<ByteArray>

    // Reads

    /**
     * The pooled Core balance a payment can spend ([coreMaxSendableDuffsOrNull]), in duffs,
     * gross of any fee; null when unknown or the cutover is not committed. Never the
     * wallet-wide total: that counts CoinJoin coins, which a payment cannot spend.
     */
    fun observeCoreMaxSendableDuffs(): Flow<Long?>

    /**
     * The Core → Core Max fee reserve, in duffs: [SdkL1SendService.maxPaymentFeeReserveDuffs],
     * the fee of spending every coin a payment can spend (CoinJoin not counted), uncapped; null
     * when the count is unknown (Max unavailable). Throws nothing but a cancellation.
     */
    suspend fun coreMaxFeeReserveDuffs(): Long?

    /**
     * The Core balance an asset lock can spend — the SDK's CONFIRMED balance (in a block or
     * InstantSend-locked), the figure the internal shield-from-wallet Max uses, capped at the
     * SDK's max-sendable — in duffs; null when either is unknown or the cutover is not
     * committed (fail closed).
     */
    suspend fun coreAssetLockEligibleDuffs(): Long?

    fun observeShieldedBalance(): Flow<Dash?>
    suspend fun platformAddressBalances(walletIdHex: String): List<FundingInput>
    suspend fun identityBalanceCredits(identityIdBase58: String): Long?

    /** True when Platform has the identity, false when it answered "none"; throws on failure. */
    suspend fun identityExists(identityIdBase58: String): Boolean

    /** The identity's DPNS label, null when it has none; throws on failure. */
    suspend fun usernameOf(identityIdBase58: String): String?
    suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long?

    /**
     * The SDK wallet's UTXO count for the asset-lock reserves, null when unknown. It counts
     * every unspent output, CoinJoin included, so it never sizes a Core payment's fee
     * ([coreMaxFeeReserveDuffs] does).
     */
    suspend fun spendableUtxoCount(): Int?

    /**
     * [SdkL1SendService.maxPaymentWouldSpendProtectedOutputs]: true when a Core payment of
     * (nearly) the whole balance could spend app-locked (CrowdNode) outputs, or the check
     * failed (fail closed). Blocking.
     */
    fun coreMaxWouldSpendProtectedOutputs(): Boolean

    // Writes

    /**
     * A Core payment of exactly [amount] to [address] through the Core send funnel, the fee on
     * top and the change back to the wallet. Never a send-all: External Send has no drain, so
     * the recipient can never receive more than [amount].
     */
    suspend fun sendCore(address: String, amount: Dash, session: WalletSession?): String
    suspend fun shieldedWithdrawToCore(walletIdHex: String, address: String, amount: Dash): SdkWriteResult<Unit>
    suspend fun shieldedTransfer(walletIdHex: String, address: String, amount: Dash): SdkWriteResult<Unit>
    suspend fun shieldedUnshield(walletIdHex: String, address: String, amount: Dash): SdkWriteResult<Unit>
    suspend fun shieldedTopUpIdentity(walletIdHex: String, identityId: ByteArray, amount: Dash): SdkWriteResult<Unit>
    suspend fun shieldFromCore(
        walletIdHex: String,
        address: String,
        amount: Dash
    ): SdkWriteResult<ShieldToAddressOutcome>
    suspend fun coreTopUpIdentity(identityIdBase58: String, amountDuffs: Long): SdkWriteResult<TopUpOutcome>

    /** [SdkTransparentTopUp.coreTopUpRoute]: never throws (except cancellation). */
    suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute

    /**
     * The unresolved Core top-up locks (unbound, from the SDK's recovery surface) whose row
     * records [identityId] as the identity they pay: an earlier Core → Identity send to that
     * identity that was interrupted after its lock was built. Throws when unreadable.
     */
    suspend fun unresolvedExternalTopUpLocks(walletIdHex: String, identityId: ByteArray): List<TrackedAssetLock>

    /**
     * Core → an identity [walletIdHex] does NOT manage, from a NEW asset lock
     * (`topUpExternalIdentityFromCore`, platform#5931): Rust fetches the identity first (an
     * unknown one fails `DashSdkError.NotFound` before anything is built) and records it on
     * the lock's row before the broadcast. [onAssetLockBuilt] runs once the lock is built
     * (platform#5933: on the SDK's worker thread, before the row is stored or the lock
     * broadcast; it must only record and return, never call the wallet or the SDK). Once it
     * ran a failure may leave the lock tracked: it is resumed ([resumeTopUpToRecordedRecipient]),
     * never rebuilt. No fee ceiling is passed (as for the managed top-up). Returns the
     * identity's new balance, also when the call completed after a cancellation.
     */
    suspend fun coreTopUpExternalIdentity(
        walletIdHex: String,
        identityId: ByteArray,
        amountDuffs: Long,
        onAssetLockBuilt: () -> Unit
    ): Long

    /**
     * Resume [lock] to the identity its row records (`resumeTopUpToRecordedRecipient`): never
     * a new lock, never another identity.
     */
    suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock)
    suspend fun platformTransfer(walletIdHex: String, to: PlatformAddressBytes, amountCredits: Long)
    /** Platform addresses → an identity [walletIdHex] MANAGES (`topUpFromAddresses`). */
    suspend fun platformTopUpIdentity(walletIdHex: String, identityId: ByteArray, inputs: List<FundingInput>)

    /**
     * Platform addresses → an identity [walletIdHex] does NOT manage
     * (`topUpIdentityFromAddresses`, platform#5860); an identity Platform does not
     * have fails `DashSdkError.NotFound` before anything is signed.
     */
    suspend fun platformTopUpExternalIdentity(walletIdHex: String, identityId: ByteArray, inputs: List<FundingInput>)
    suspend fun identityWithdraw(walletIdHex: String, fromId: ByteArray, amountCredits: Long, coreAddress: String)
    suspend fun identityTransferToAddress(
        walletIdHex: String,
        fromId: ByteArray,
        to: PlatformAddressBytes,
        amountCredits: Long
    )
    suspend fun identityTransfer(walletIdHex: String, fromId: ByteArray, toId: ByteArray, amountCredits: Long)

    // Platform → Core (partial withdrawal)

    /**
     * The SDK's AUTO-withdrawal preflight of [walletIdHex]'s Platform payment account
     * ([PLATFORM_WITHDRAW_ACCOUNT_INDEX]) at [WithdrawalCoreFeeRate]
     * (`preflightWithdrawal`, an on-chain read; signs and spends nothing); throws when
     * unreadable.
     */
    suspend fun platformWithdrawalPreflight(walletIdHex: String): PlatformWithdrawalPreflight

    /** The version-locked minimum input amount of a Platform-address transition, in credits; throws when unreadable. */
    suspend fun platformMinInputCredits(walletIdHex: String): Long

    /**
     * `withdrawCredits(coreAddress, inputs, …)`: withdraw exactly [inputs] (each one's credits
     * from its address) to [coreAddress] at [WithdrawalCoreFeeRate]. Throws on
     * failure (classified by [classifyBroadcastFailure]).
     */
    suspend fun platformWithdraw(walletIdHex: String, coreAddress: String, inputs: List<FundingInput>)

    // → Shielded (third-party Orchard address); the [ShieldedBalanceService] write pipeline

    /** [ShieldedBalanceService.shieldFromCreditsToAddress] (Type 15 to [address]). */
    suspend fun platformShieldTo(walletIdHex: String, address: String, amount: Dash): SdkWriteResult<Unit>

    /** [ShieldedBalanceService.shieldFromIdentityToAddress] (Type 21 from [fromId] to [address]). */
    suspend fun identityShieldTo(
        walletIdHex: String,
        fromId: ByteArray,
        address: String,
        amount: Dash
    ): SdkWriteResult<Unit>

    // Core → Platform (`fundFromAssetLockExternal`)

    /**
     * The L1 funding gate ([SdkL1SendService.probeSendGate]): true only while the SDK's own
     * Core wallet has a complete, current view of the chain to build an asset lock from.
     */
    fun coreFundingGateOpen(): Boolean

    /**
     * Run [build], a FRESH asset-lock build, under the pending-payment funding gate's shared
     * selection lock ([de.schildbach.wallet.payments.PendingPaymentFundingGate]); null (nothing
     * run) while an uncertain earlier payment's inputs are exposed or a wallet wipe ran.
     */
    suspend fun <T> withFreshCoreFunding(build: suspend () -> T): T?

    /**
     * Run [block] with no top-up recovery drain in progress
     * ([SdkTopUpRecoveryService.excludingDrain]): the external top-up's resume-or-build
     * decision and its call run in [block], so the drain cannot consume the lock it found in
     * between.
     */
    suspend fun <T> excludingTopUpRecovery(block: suspend () -> T): T

    /**
     * A P2PKH address of [walletIdHex]'s own Platform payment account
     * ([EXTERNAL_FUNDING_PLATFORM_ACCOUNT_INDEX]) other than [excludeHash], for the remainder:
     * never the address Receive advertises, never a used one and never one held by
     * [reservedHashes] ([unadvertisedOwnRowOrNull], the selection the wallet's other
     * self-payments use; Receive skips the same [reservedHashes]). The pick is HELD for the
     * process lifetime ([ShieldedBalanceService.pickAndHoldOwnPlatformRow]), whatever the
     * funding's outcome. Null when there is none; throws when unreadable.
     */
    suspend fun ownPlatformRemainderAddress(
        walletIdHex: String,
        excludeHash: ByteArray,
        reservedHashes: Set<String>
    ): PlatformAddressBytes?

    /**
     * [ShieldedBalanceService.heldSelfPaymentAddressHashes]: the hex P2PKH hashes of own Platform
     * addresses this process's self-payments hold. An in-memory snapshot; never throws.
     */
    fun heldSelfPaymentAddressHashes(): Set<String>

    /**
     * `fundFromAssetLockExternal` of [record] from its wallet (BIP44 account
     * [EXTERNAL_FUNDING_ACCOUNT_INDEX]): locks [PendingPlatformFunding.lockDuffs] and pays
     * [PendingPlatformFunding.recipients]. [onAssetLockBuilt] gets the new lock's outpoint key
     * synchronously on an SDK thread, before broadcast. Throws on failure.
     */
    suspend fun fundPlatformExternal(record: PendingPlatformFunding, onAssetLockBuilt: (outPointHex: String) -> Unit)

    /**
     * `resumeFundFromAssetLockExternal` of [record]'s tracked lock
     * ([PendingPlatformFunding.outPointHex], required) with exactly its recipients. Throws on
     * failure (an already-consumed lock as `AssetLockAlreadyConsumed`, see
     * [isAssetLockAlreadyConsumed]).
     */
    suspend fun resumePlatformFundingExternal(record: PendingPlatformFunding)

    /**
     * The SDK's tracked status of [walletIdHex]'s asset lock [outPointHex]
     * ([ASSET_LOCK_STATUS_CONSUMED] = done), null when the SDK tracks no such lock of that
     * wallet; throws when unreadable.
     */
    suspend fun trackedAssetLockStatus(walletIdHex: String, outPointHex: String): Int?

    /**
     * Whether [walletIdHex] has any Platform-address funding lock
     * ([ASSET_LOCK_FUNDING_TYPE_ADDRESS_TOPUP]) that is not Consumed, other than the locks
     * [excludingOutPoints] (`<display txid>:<vout>`, case-insensitive); throws when unreadable.
     */
    suspend fun hasUnconsumedAddressFundingLocks(walletIdHex: String, excludingOutPoints: Set<String>): Boolean
}

/** Production [ExternalSendSource]. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class DashSdkExternalSendSource(
    private val sdkService: DashSdkService,
    private val sendPaymentService: SendPaymentService,
    private val sdkL1SendService: SdkL1SendService,
    private val cutoverUiDataService: CutoverUiDataService,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val transparentTopUp: SdkTransparentTopUp,
    private val usernameQueries: SdkUsernameQueries,
    private val dashPayConfig: DashPayConfig,
    private val identityConfig: BlockchainIdentityConfig,
    private val walletData: WalletData,
    private val fundingGate: PendingPaymentFundingGate,
    private val topUpRecovery: SdkTopUpRecoveryService
) : ExternalSendSource {

    private suspend fun manager(): org.dashfoundation.dashsdk.wallet.PlatformWalletManager =
        sdkService.startedWalletManager()

    /** The PINNED wallet — never "whichever is current". */
    private suspend fun wallet(walletIdHex: String): org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet =
        checkNotNull(manager().wallets.value[walletIdHex]) { "SDK wallet not loaded" }

    override fun currentCoreSession(): WalletSession? = sendPaymentService.currentWalletSession()

    override suspend fun boundWalletIdOrNull(): String? = sdkService.boundWalletIdOrNull()

    override fun currentBoundWalletIdOrNull(): String? = sdkService.loadedWalletIds().singleOrNull()

    override suspend fun cutoverCommittedOrThrow(): Boolean = sdkL1SendService.cutoverCommittedOrThrow()

    override suspend fun shieldedEnabledOrThrow(): Boolean = dashPayConfig.shieldedEnabledOrThrow()

    override suspend fun ownIdentityIdOrThrow(): String? = identityConfig.ownIdentityIdOrThrow()

    override fun observeOwnIdentityId(): Flow<Result<String?>> =
        combine(
            identityConfig.observePreservingErrors(BlockchainIdentityConfig.IDENTITY_ID),
            identityConfig.observePreservingErrors(BlockchainIdentityConfig.CREATION_STATE)
        ) { id, state -> Result.success(ownRegisteredIdentity(id, state)) }
            .retryReadErrors(
                Result.failure(IllegalStateException("identity record unreadable")),
                onError = logReadRetry("identity record")
            )

    override suspend fun managedIdentityIds(walletIdHex: String): List<ByteArray> =
        wallet(walletIdHex).inMemoryIdentityStates().filter { !it.watched }.map { it.identityId }

    override fun observeCoreMaxSendableDuffs(): Flow<Long?> =
        combine(
            sdkL1SendService.cutoverCommittedFlow(),
            cutoverUiDataService.sdkMaxSendable
        ) { committed, maxSendable -> coreMaxSendableDuffsOrNull(committed, maxSendable?.value) }


    override suspend fun coreMaxFeeReserveDuffs(): Long? = sdkL1SendService.maxPaymentFeeReserveDuffs()

    override suspend fun coreAssetLockEligibleDuffs(): Long? =
        combine(
            sdkL1SendService.cutoverCommittedFlow(),
            cutoverUiDataService.sdkConfirmedBalance,
            cutoverUiDataService.sdkMaxSendable
        ) { committed, confirmed, maxSendable ->
            // Only the SDK's own figures (ShieldedTransferViewModel's post-cutover source);
            // never the frozen dashj ChainLocked fallback. The confirmed balance is wallet-wide,
            // so it is capped by the SDK's max-sendable (the spendable sum, CoinJoin excluded).
            // No per-funding-account figure is published, so this is the closest cheap bound;
            // either figure unknown → unknown (no fallback to the other).
            if (committed == true && confirmed != null && maxSendable != null) {
                minOf(confirmed.value, maxSendable.value)
            } else {
                null
            }
        }.first()

    override fun observeShieldedBalance(): Flow<Dash?> =
        flow { emitAll(dashPayConfig.observePreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED)) }
            // Any other DashPayConfig write re-emits the flag; don't restart the balance feeds for it.
            .distinctUntilChanged()
            .flatMapLatest { enabled ->
                if (enabled != true) {
                    flowOf(null)
                } else {
                    // The raw store balance (never the display form), READY-gated, and
                    // unknown while a shielded spend reconciles: until it settles the store
                    // can count an ambiguous spend's reserved inputs as unspent, or read an
                    // intermediate balance, so Max never offers either.
                    combine(
                        shieldedBalanceService.observeShieldedBalance(),
                        shieldedBalanceService.shieldedSyncStatus,
                        shieldedBalanceService.shieldedSpendReconciling
                    ) { balance, status, reconciling -> sendableShieldedBalance(balance, status, reconciling) }
                }
            }
            .retryReadErrors(null, onError = logReadRetry("shielded balance"))

    override suspend fun platformAddressBalances(walletIdHex: String): List<FundingInput> =
        wallet(walletIdHex).addressesWithBalances()

    override suspend fun identityBalanceCredits(identityIdBase58: String): Long? {
        sdkService.ensureStarted()
        val sdk = checkNotNull(sdkService.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
        return sdk.identities.fetchBalance(identityIdBase58)
    }

    override suspend fun identityExists(identityIdBase58: String): Boolean {
        sdkService.ensureStarted()
        val sdk = checkNotNull(sdkService.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
        return sdk.identities.fetch(identityIdBase58) != null
    }

    override suspend fun usernameOf(identityIdBase58: String): String? {
        val documents = checkNotNull(usernameQueries.getDomainDocumentsByOwnerOrNull(identityIdBase58)) {
            "DPNS lookup unavailable"
        }
        return documents.firstNotNullOfOrNull { it.data["label"] as? String }
    }

    override suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long? =
        shieldedBalanceService.estimateShieldedFeeCredits(kind)

    override suspend fun spendableUtxoCount(): Int? = walletData.spendableUtxoCount().takeIf { it > 0 }

    override fun coreMaxWouldSpendProtectedOutputs(): Boolean = sdkL1SendService.maxPaymentWouldSpendProtectedOutputs()

    override suspend fun sendCore(address: String, amount: Dash, session: WalletSession?): String =
        sendPaymentService.sendCoins(address, amount, emptyWallet = false, session = session)

    override suspend fun shieldedWithdrawToCore(walletIdHex: String, address: String, amount: Dash) =
        shieldedBalanceService.withdrawToCoreExternal(address, amount, walletIdHex)

    override suspend fun shieldedTransfer(walletIdHex: String, address: String, amount: Dash) =
        shieldedBalanceService.transferShieldedExternal(address, amount, walletIdHex)

    override suspend fun shieldedUnshield(walletIdHex: String, address: String, amount: Dash) =
        shieldedBalanceService.unshieldToPlatformAddress(address, amount, walletIdHex)

    override suspend fun shieldedTopUpIdentity(walletIdHex: String, identityId: ByteArray, amount: Dash) =
        shieldedBalanceService.topUpIdentityFromShielded(identityId, amount, walletIdHex)

    override suspend fun shieldFromCore(walletIdHex: String, address: String, amount: Dash) =
        shieldedBalanceService.shieldFromWalletToAddress(address, amount, walletIdHex)

    override suspend fun coreTopUpIdentity(identityIdBase58: String, amountDuffs: Long): SdkWriteResult<TopUpOutcome> =
        transparentTopUp.topUpReportingLockTxId(identityIdBase58, amountDuffs, newUserIntent = true)

    override suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute =
        transparentTopUp.coreTopUpRoute(identityIdBase58)

    override suspend fun unresolvedExternalTopUpLocks(
        walletIdHex: String,
        identityId: ByteArray
    ): List<TrackedAssetLock> =
        manager().trackedIdentityRecoveryAssetLocks(walletIdBytes(walletIdHex))
            .filter { it.recordsExternalTopUpTo(identityId) }

    override suspend fun coreTopUpExternalIdentity(
        walletIdHex: String,
        identityId: ByteArray,
        amountDuffs: Long,
        onAssetLockBuilt: () -> Unit
    ): Long {
        val manager = manager()
        return manager.identityCredits.topUpExternalIdentityFromCore(
            walletHandle = wallet(walletIdHex).handle,
            identityId = identityId,
            amountDuffs = amountDuffs,
            accountIndex = EXTERNAL_FUNDING_ACCOUNT_INDEX,
            coreSignerHandle = manager.mnemonicResolverHandle,
            maxFeeDuffs = null,
            onAssetLockBuilt = { onAssetLockBuilt() }
        )
    }

    override suspend fun resumeTopUpToRecordedRecipient(walletIdHex: String, lock: TrackedAssetLock) {
        val manager = manager()
        manager.identityCredits.resumeTopUpToRecordedRecipient(
            walletHandle = wallet(walletIdHex).handle,
            lock = lock,
            coreSignerHandle = manager.mnemonicResolverHandle
        )
    }

    override suspend fun platformTransfer(walletIdHex: String, to: PlatformAddressBytes, amountCredits: Long) {
        val manager = manager()
        wallet(walletIdHex).transferCredits(
            outputs = listOf(
                org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet.CreditOutput(to.addressType, to.hash, amountCredits)
            ),
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun platformTopUpIdentity(walletIdHex: String, identityId: ByteArray, inputs: List<FundingInput>) {
        val manager = manager()
        manager.identityCredits.topUpFromAddresses(
            walletHandle = wallet(walletIdHex).handle,
            identityId = identityId,
            inputs = inputs,
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun platformTopUpExternalIdentity(
        walletIdHex: String,
        identityId: ByteArray,
        inputs: List<FundingInput>
    ) {
        val manager = manager()
        manager.identityCredits.topUpIdentityFromAddresses(
            walletHandle = wallet(walletIdHex).handle,
            identityId = identityId,
            inputs = inputs,
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun identityWithdraw(walletIdHex: String, fromId: ByteArray, amountCredits: Long, coreAddress: String) {
        val manager = manager()
        manager.identityCredits.withdraw(
            walletHandle = wallet(walletIdHex).handle,
            identityId = fromId,
            amount = amountCredits,
            toAddress = coreAddress,
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun identityTransferToAddress(
        walletIdHex: String,
        fromId: ByteArray,
        to: PlatformAddressBytes,
        amountCredits: Long
    ) {
        val manager = manager()
        manager.identityCredits.transferToAddresses(
            walletHandle = wallet(walletIdHex).handle,
            fromIdentityId = fromId,
            outputs = listOf(FundingInput(to.addressType, to.hash, amountCredits)),
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun identityTransfer(walletIdHex: String, fromId: ByteArray, toId: ByteArray, amountCredits: Long) {
        val manager = manager()
        manager.identityCredits.transfer(
            walletHandle = wallet(walletIdHex).handle,
            fromIdentityId = fromId,
            toIdentityId = toId,
            amount = amountCredits,
            signerHandle = manager.signerHandle
        )
    }

    override suspend fun platformWithdrawalPreflight(walletIdHex: String): PlatformWithdrawalPreflight {
        val preflight = wallet(walletIdHex).preflightWithdrawal(
            accountIndex = PLATFORM_WITHDRAW_ACCOUNT_INDEX,
            coreFeePerByte = WithdrawalCoreFeeRate.duffsPerByte()
        )
        return PlatformWithdrawalPreflight(preflight.canWithdraw, preflight.estimatedFee)
    }

    override suspend fun platformMinInputCredits(walletIdHex: String): Long = wallet(walletIdHex).minAmounts().minInput

    override suspend fun platformWithdraw(walletIdHex: String, coreAddress: String, inputs: List<FundingInput>) {
        val manager = manager()
        wallet(walletIdHex).withdrawCredits(
            coreAddress = coreAddress,
            inputs = inputs.map {
                org.dashfoundation.dashsdk.wallet.ManagedPlatformWallet.WithdrawalInput(it.addressType, it.hash, it.credits)
            },
            coreFeePerByte = WithdrawalCoreFeeRate.duffsPerByte(),
            signerHandle = manager.signerHandle,
            accountIndex = PLATFORM_WITHDRAW_ACCOUNT_INDEX
        )
    }

    override suspend fun platformShieldTo(walletIdHex: String, address: String, amount: Dash) =
        shieldedBalanceService.shieldFromCreditsToAddress(address, amount, walletIdHex)

    override suspend fun identityShieldTo(walletIdHex: String, fromId: ByteArray, address: String, amount: Dash) =
        shieldedBalanceService.shieldFromIdentityToAddress(fromId, address, amount, walletIdHex)

    override fun coreFundingGateOpen(): Boolean = sdkL1SendService.probeSendGate().allowed

    override suspend fun <T> withFreshCoreFunding(build: suspend () -> T): T? =
        fundingGate.selectionLock.selectIfAllowed({ fundingGate.isFreshFundingBlocked() }, build)?.value

    override suspend fun <T> excludingTopUpRecovery(block: suspend () -> T): T = topUpRecovery.excludingDrain(block)

    private suspend fun database(): org.dashfoundation.dashsdk.persistence.DashDatabase {
        sdkService.ensureStarted()
        return checkNotNull(sdkService.databaseOrNull()) { "SDK database missing after ensureStarted()" }
    }

    private fun walletIdBytes(walletIdHex: String): ByteArray =
        checkNotNull(walletIdFromHex(walletIdHex)) { "malformed SDK wallet id" }

    override fun heldSelfPaymentAddressHashes(): Set<String> = shieldedBalanceService.heldSelfPaymentAddressHashes()

    override suspend fun ownPlatformRemainderAddress(
        walletIdHex: String,
        excludeHash: ByteArray,
        reservedHashes: Set<String>
    ): PlatformAddressBytes? {
        val walletId = walletIdBytes(walletIdHex)
        val dao = database().platformAddressDao()
        // Picked and HELD for the process lifetime in one step under the self-payment selection
        // lock, like an internal transfer's destination: the durable funding record alone does
        // not protect the row once a sweep clears it, and Receive may have advanced past it by
        // then. [held] adds the pending fundings' and the held self-payment rows to
        // [reservedHashes]; the advertised row is computed over ALL the wallet's rows with the
        // same reservations, as Receive does, before the remainder's own filter.
        return shieldedBalanceService.pickAndHoldOwnPlatformRow(
            reservedHashes,
            holdHashHex = { Utils.HEX.encode(it.hash) }
        ) { held ->
            val rows = dao.observeByWallet(walletId).first()
            unadvertisedOwnRowOrNull(
                rows,
                isUsed = { it.isUsed },
                isReserved = { isReservedPlatformRow(held, it.addressType, it.addressHash) },
                index = { it.addressIndex }
            ) {
                it.accountIndex == EXTERNAL_FUNDING_PLATFORM_ACCOUNT_INDEX &&
                    it.addressType == 0 &&
                    it.addressHash.size == 20 &&
                    !it.addressHash.contentEquals(excludeHash)
            }?.let { PlatformAddressBytes(0, it.addressHash.copyOf()) }
        }
    }

    override suspend fun fundPlatformExternal(record: PendingPlatformFunding, onAssetLockBuilt: (String) -> Unit) {
        val manager = manager()
        wallet(record.walletIdHex).fundFromAssetLockExternal(
            amountDuffs = record.lockDuffs,
            fundingAccountIndex = EXTERNAL_FUNDING_ACCOUNT_INDEX,
            platformAccountIndex = EXTERNAL_FUNDING_PLATFORM_ACCOUNT_INDEX,
            recipients = record.recipients,
            signerHandle = manager.signerHandle,
            coreSignerHandle = manager.mnemonicResolverHandle,
            onAssetLockBuilt = { outPoint -> onAssetLockBuilt(outPoint.outPointHex) }
        )
    }

    override suspend fun resumePlatformFundingExternal(record: PendingPlatformFunding) {
        val outPoint = checkNotNull(record.outPointHex?.let(::parseOutPointHex)) { "no lock outpoint recorded" }
        val manager = manager()
        wallet(record.walletIdHex).resumeFundFromAssetLockExternal(
            outPointTxid = outPoint.first,
            outPointVout = outPoint.second,
            platformAccountIndex = EXTERNAL_FUNDING_PLATFORM_ACCOUNT_INDEX,
            recipients = record.recipients,
            signerHandle = manager.signerHandle,
            coreSignerHandle = manager.mnemonicResolverHandle
        )
    }

    override suspend fun trackedAssetLockStatus(walletIdHex: String, outPointHex: String): Int? {
        val walletId = walletIdBytes(walletIdHex)
        return database().assetLockDao().getByOutPointHex(outPointHex)
            ?.takeIf { it.walletId.contentEquals(walletId) }
            ?.statusRaw
    }

    override suspend fun hasUnconsumedAddressFundingLocks(walletIdHex: String, excludingOutPoints: Set<String>): Boolean {
        val excluded = excludingOutPoints.mapTo(HashSet()) { it.lowercase() }
        return database().assetLockDao()
            .observeByWalletAndFundingType(walletIdBytes(walletIdHex), ASSET_LOCK_FUNDING_TYPE_ADDRESS_TOPUP)
            .first()
            .any { it.statusRaw != ASSET_LOCK_STATUS_CONSUMED && it.outPointHex.lowercase() !in excluded }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(DashSdkExternalSendSource::class.java)
    }
}

// ── Service ───────────────────────────────────────────────────────────

/**
 * Default [ExternalSendService]. Orchestration only; every money move goes through an
 * existing hardened path (the Core send funnel, [ShieldedBalanceService]'s write
 * pipeline, [SdkTransparentTopUp]) or one SDK credits call classified by
 * [classifyBroadcastFailure].
 *
 * Funds safety, in order, for every [send]:
 * 1. the Core [WalletSession] is captured before anything suspends (and the SDK wallet id
 *    by the caller, at confirmation);
 * 2. single-flight: a concurrent send is refused ([NotSentReason.IN_PROGRESS]);
 * 3. cutover committed (and the shielded flag for a shielded leg), error-preserving;
 * 4. the SDK wallet the caller captured at confirmation (non-suspending,
 *    [ExternalSendService.currentWalletIdOrNull]) must be the bound one — a different or
 *    missing wallet is [NotSentReason.GENERIC] with nothing called; then
 *    [externalSendSupport] is enforced here (not only in the UI) with the own-identity
 *    facts read from the SDK;
 * 5. right before the one write, the bound wallet is read again — a different wallet
 *    is [NotSentReason.GENERIC] with nothing called — and the write is pinned to the
 *    captured id;
 * 6. the outcome: Broadcast → Sent, NotBroadcast → NotSent, Ambiguous / anything
 *    unclassified → [ExternalSendResult.MayHaveGoneThrough] (terminal). Core → Platform
 *    additionally persists its recipients before the call and is never NotSent once its
 *    asset lock was built ([sendCoreToPlatform], [resumePendingPlatformFunding]); Core → an
 *    identity this wallet does not manage resumes an unresolved lock recording that identity
 *    instead of building a second one, and is never NotSent once its lock may exist
 *    ([sendCoreToExternalIdentity]).
 */
@Singleton
class ExternalSendServiceImpl internal constructor(
    private val source: ExternalSendSource,
    private val network: AddressNetwork,
    private val platformFundingStore: PlatformFundingStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val balancePollMs: Long = BALANCE_POLL_MS,
    private val retryDelayMs: (Long) -> Long = ::readRetryDelayMs,
    private val newFundingId: () -> String = { UUID.randomUUID().toString() },
    /**
     * Seed the asset-lock kind ([AssetLockKind.PLATFORM]) in-memory the instant a
     * Core → Platform lock is built, so the first classification of the L1 lock reads
     * "Platform" instead of momentarily "Internal" while the SDK's `asset_locks` row
     * lands — mirroring the shield/top-up/invite paths. No-op default keeps the
     * host-JVM tests inert.
     */
    private val seedAssetLockKind: (displayHex: String, kind: AssetLockKind) -> Unit = { _, _ -> },
    /**
     * The wallet-wipe barrier every submission holds shared ([submitUnderWipeBarrier]): the app's
     * one [FundingSelectionLock], the one Reset Wallet raises. No default: a private lock is one
     * no wipe raises.
     */
    private val fundingSelection: FundingSelectionLock,
    /**
     * A send that may have changed one of this wallet's Platform-address balances
     * ([changesPlatformBalance]) was submitted (or may have been): prod wires [PlatformAddressSyncService.schedulePlatformResync] (sync-now requests at
     * 0 / 4 / 12 s, iOS `schedulePlatformResync`, each one SDK pass).
     * No-op default keeps host tests inert.
     */
    private val onPlatformBalanceChanged: () -> Unit = {},
    /**
     * Enqueue the top-up recovery drain ([de.schildbach.wallet.service.platform.work.ResumeTopUpsOperation],
     * one unique work, appended): prod wires it; no-op default keeps host tests inert. May throw; the
     * caller contains it.
     */
    private val scheduleTopUpRecovery: () -> Unit = {}
) : ExternalSendService {

    @Inject
    constructor(
        sdkService: DashSdkService,
        sendPaymentService: SendPaymentService,
        sdkL1SendService: SdkL1SendService,
        cutoverUiDataService: CutoverUiDataService,
        shieldedBalanceService: ShieldedBalanceService,
        transparentTopUp: SdkTransparentTopUp,
        usernameQueries: SdkUsernameQueries,
        dashPayConfig: DashPayConfig,
        identityConfig: BlockchainIdentityConfig,
        walletData: WalletData,
        fundingGate: PendingPaymentFundingGate,
        assetLockKindResolver: AssetLockKindResolver,
        platformAddressSyncService: dagger.Lazy<PlatformAddressSyncService>,
        topUpRecovery: SdkTopUpRecoveryService,
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context
    ) : this(
        source = DashSdkExternalSendSource(
            sdkService, sendPaymentService, sdkL1SendService, cutoverUiDataService, shieldedBalanceService,
            transparentTopUp, usernameQueries, dashPayConfig, identityConfig, walletData, fundingGate,
            topUpRecovery
        ),
        network = AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id),
        platformFundingStore = DashPayConfigPlatformFundingStore(dashPayConfig),
        seedAssetLockKind = { displayHex, kind -> assetLockKindResolver.seed(displayHex, kind) },
        fundingSelection = fundingGate.selectionLock,
        onPlatformBalanceChanged = { platformAddressSyncService.get().schedulePlatformResync() },
        scheduleTopUpRecovery = {
            val application = checkNotNull(context.applicationContext as? android.app.Application) {
                "no Application to schedule top-up recovery from"
            }
            // Appended, never dropped: a drain run that already passed this send's lock, or waits
            // in retry backoff, must not swallow it.
            de.schildbach.wallet.service.platform.work.ResumeTopUpsOperation(application)
                .enqueue(androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
    )

    /** Single-flight for [send] AND [resumePendingPlatformFunding]: the one owner of the funding record. */
    private val inFlight = AtomicBoolean(false)

    /** [resumePendingPlatformFunding] attempts per funding id, this process. */
    private val platformResumeAttempts = ConcurrentHashMap<String, Int>()

    // ── Reads ─────────────────────────────────────────────────────────

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun observeBalance(source: SendBalance): Flow<Dash?> = when (source) {
        SendBalance.CORE -> this.source.observeCoreMaxSendableDuffs().map { duffs -> duffs?.let(::Dash) }
        SendBalance.SHIELDED -> this.source.observeShieldedBalance()
        SendBalance.PLATFORM -> polled { walletIdHex ->
            val credits = this.source.platformAddressBalances(walletIdHex)
                .fold(0L) { acc, input -> Math.addExact(acc, input.credits) }
            creditsToDash(credits)
        }
        // distinctUntilChanged: an unrelated config write re-emits the same identity, which
        // would otherwise restart the poll and re-fetch the balance at once.
        SendBalance.IDENTITY -> this.source.observeOwnIdentityId().distinctUntilChanged().flatMapLatest { own ->
            val id = own.getOrNull()
            if (own.isFailure || id == null) {
                flowOf(null)
            } else {
                polled { _ -> this.source.identityBalanceCredits(id)?.takeIf { it >= 0 }?.let(::creditsToDash) }
            }
        }
    }.retryReadErrors(null, retryDelayMs, logReadRetry("$source balance", retryDelayMs)).distinctUntilChanged()

    /** Poll [read] (null on failure) on IO every [balancePollMs] while collected. */
    private fun polled(read: suspend (walletIdHex: String) -> Dash?): Flow<Dash?> = flow {
        while (true) {
            val value = try {
                withContext(ioDispatcher) { source.boundWalletIdOrNull()?.let { read(it) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("external send: balance read failed; unknown ({})", safeErrorSummary(e))
                null
            }
            emit(value)
            delay(balancePollMs)
        }
    }

    override fun observeHasIdentity(): Flow<Boolean?> =
        source.observeOwnIdentityId()
            .map<Result<String?>, Boolean?> { result -> if (result.isFailure) null else result.getOrNull() != null }
            .retryReadErrors(null, retryDelayMs, logReadRetry("identity record", retryDelayMs))
            .distinctUntilChanged()

    override fun currentWalletIdOrNull(): String? = try {
        source.currentBoundWalletIdOrNull()
    } catch (e: Exception) {
        log.warn("external send: bound wallet unreadable ({})", safeErrorSummary(e))
        null
    }

    override suspend fun isOwnIdentity(identityIdBase58: String): Boolean? {
        val target = decodeIdentityId(identityIdBase58) ?: return false
        return try {
            withContext(ioDispatcher) {
                val walletIdHex = source.boundWalletIdOrNull() ?: return@withContext null
                source.managedIdentityIds(walletIdHex).any { it.contentEquals(target) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("external send: managed-identity lookup failed; unknown ({})", safeErrorSummary(e))
            null
        }
    }

    override suspend fun resolveIdentity(identityIdBase58: String): IdentityResolution {
        val id = identityIdBase58.trim()
        if (decodeIdentityId(id) == null) return IdentityResolution.NotFound
        val exists = try {
            withContext(ioDispatcher) { source.identityExists(id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("external send: identity lookup failed; unknown ({})", safeErrorSummary(e))
            return IdentityResolution.Unknown
        }
        if (!exists) return IdentityResolution.NotFound
        // The name is display-only: a failed name lookup still confirms the identity.
        val username = try {
            withContext(ioDispatcher) { source.usernameOf(id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("external send: username lookup failed; showing the identity without a name ({})", safeErrorSummary(e))
            null
        }
        return IdentityResolution.Found(username)
    }

    /**
     * The managed identity's route ([SdkTransparentTopUp.coreTopUpRoute]); for an identity this
     * wallet does not manage, which that route cannot tell ([CoreTopUpRoute.UNKNOWN]), the
     * external top-up's own resume gate ([sendCoreToExternalIdentity]): an unresolved lock
     * recording the identity is resumed ([CoreTopUpRoute.RESUMES_LOCK]), otherwise a new lock is
     * built ([CoreTopUpRoute.NEW_LOCK], held to the minimum on the amount page). "Managed" is the
     * send's own test ([ExternalSendSource.managedIdentityIds], watched identities excluded). A
     * managed identity whose route is unknown, or a read that fails, stays [CoreTopUpRoute.UNKNOWN].
     */
    override suspend fun coreTopUpRoute(identityIdBase58: String): CoreTopUpRoute = try {
        withContext(ioDispatcher) {
            val target = decodeIdentityId(identityIdBase58.trim())
            val walletIdHex = target?.let { source.boundWalletIdOrNull() }
            when {
                target == null || walletIdHex == null -> source.coreTopUpRoute(identityIdBase58)
                // The same managed set the send picks its call by: an identity the SDK only
                // watches is not managed there, so it reads the external gate here too, never
                // the managed top-up's (whose lookup does not skip watched identities).
                source.managedIdentityIds(walletIdHex).any { it.contentEquals(target) } ->
                    source.coreTopUpRoute(identityIdBase58)
                source.unresolvedExternalTopUpLocks(walletIdHex, target).isNotEmpty() -> CoreTopUpRoute.RESUMES_LOCK
                else -> CoreTopUpRoute.NEW_LOCK
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("external send: top-up preflight failed; unknown ({})", safeErrorSummary(e))
        CoreTopUpRoute.UNKNOWN
    }

    override suspend fun estimateFee(source: SendBalance, destinationKind: SendBalance, isMax: Boolean): FeeEstimate? =
        try {
            withContext(ioDispatcher) { estimateFeeInner(source, destinationKind, isMax) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("external send: fee estimate failed; unknown ({})", safeErrorSummary(e))
            null
        }

    /**
     * - Core → Core: the fee of spending every coin a payment can spend, CoinJoin not counted
     *   ([ExternalSendSource.coreMaxFeeReserveDuffs]), null when their count is unknown. A Max
     *   ([isMax]) spends every one of those coins and takes this OUT of the amount (the
     *   recipient receives `amount − reserve`, [sendCoreToCore]). Any other send pays it on top,
     *   and for it the figure is an upper bound only while it is at most
     *   [SEND_ALL_FEE_RESERVE_DUFFS] ([coreTypedPaymentFeeDuffs]); above that it is unknown. Not exact: the engine charges the fee of the coins
     *   it selects.
     * - Core → Shielded: the shield pool fee ([shieldPoolFeeDuffs]), paid ON TOP of the
     *   amount ([send] locks `amount + pool fee`, the recipient receives `amount`); the L1
     *   fee of the lock is extra and unknown, so not exact.
     * - Core → Platform: [coreToPlatformFeeDuffs], paid ON TOP of the amount — the L1
     *   asset-lock fee reserve (an upper bound) plus the Platform-fee margin, whose unused
     *   part lands on the wallet's own Platform address. Not exact; null when the UTXO
     *   count is unknown.
     * - Core → Identity: only the L1 asset-lock fee reserve ([assetLockMaxFeeReserve], an
     *   upper bound), paid ON TOP of the amount — the top-up locks exactly the amount
     *   ([ExternalSendSource.coreTopUpIdentity]). Platform's top-up fee is metered by Rust
     *   and taken out of the locked amount, so it is not included. Not exact; null when the
     *   UTXO count is unknown.
     * - Shielded → *: the flat single-note pool fee of the transition; more notes cost more.
     *   Shielded → Core adds the asset unlock's [withdrawalCoreFeeDuffs], withdrawn on top
     *   of the amount.
     * - Platform → *, Identity → *: Rust meters the real fee at execution, so each figure is an
     *   approximation (the iOS wallet's figures; never exact, never read by the send). The source
     *   pays it on top of the amount, so the confirm sheet's Total is amount + fee, with "~":
     *   - Platform → Core: the SDK withdrawal preflight's fee
     *     ([ExternalSendSource.platformWithdrawalPreflight], the fee payer's reserve for every
     *     withdrawable address, so an upper bound for the inputs the send picks), rounded up to
     *     duffs, plus the asset unlock's [withdrawalCoreFeeDuffs], withdrawn on top of the
     *     amount. Null when no wallet is bound, the account cannot withdraw, or the preflight
     *     reports no fee.
     *   - Platform → Platform: [PLATFORM_TO_PLATFORM_FEE_ESTIMATE_CREDITS].
     *   - Platform → Shielded: the SDK's 2-action shielded fee ([ShieldedFeeKind.TRANSFER]).
     *   - Platform → Identity: [PLATFORM_TO_IDENTITY_FEE_ESTIMATE_CREDITS].
     *   - Identity → Core: [IDENTITY_TO_CORE_FEE_ESTIMATE_CREDITS], plus the asset unlock's
     *     [withdrawalCoreFeeCredits], withdrawn on top of the amount (as Platform → Core).
     *   - Identity → Platform: [IDENTITY_TO_PLATFORM_FEE_ESTIMATE_CREDITS].
     *   - Identity → Shielded, Identity → Identity: no figure (the iOS wallet shows none), null.
     */
    private suspend fun estimateFeeInner(
        source: SendBalance,
        destinationKind: SendBalance,
        isMax: Boolean
    ): FeeEstimate? =
        when (source) {
            SendBalance.CORE -> when (destinationKind) {
                SendBalance.CORE -> if (isMax) {
                    this.source.coreMaxFeeReserveDuffs()?.let { FeeEstimate(Dash(it), exact = false) }
                } else {
                    coreTypedPaymentFeeDuffs(this.source.coreMaxFeeReserveDuffs())?.let { FeeEstimate(Dash(it), exact = false) }
                }
                SendBalance.SHIELDED -> this.source.shieldedFeeCredits(ShieldedFeeKind.TRANSFER)?.let {
                    FeeEstimate(Dash(shieldPoolFeeDuffs(it)), exact = false)
                }
                SendBalance.PLATFORM -> this.source.spendableUtxoCount()?.let {
                    FeeEstimate(Dash(coreToPlatformFeeDuffs(it)), exact = false)
                }
                SendBalance.IDENTITY -> this.source.spendableUtxoCount()?.let {
                    FeeEstimate(assetLockMaxFeeReserve(it), exact = false)
                }
            }
            SendBalance.SHIELDED -> this.source.shieldedFeeCredits(shieldedKindFor(destinationKind))?.let {
                val poolFee = ceilCreditsToDuffs(it)
                val fee = if (destinationKind == SendBalance.CORE) {
                    Math.addExact(poolFee, withdrawalCoreFeeDuffs())
                } else {
                    poolFee
                }
                FeeEstimate(Dash(fee), exact = false)
            }
            SendBalance.PLATFORM -> when (destinationKind) {
                SendBalance.CORE -> platformToCoreFeeDuffsOrNull()?.let { FeeEstimate(Dash(it), exact = false) }
                SendBalance.PLATFORM -> approximateCreditsFee(PLATFORM_TO_PLATFORM_FEE_ESTIMATE_CREDITS)
                SendBalance.SHIELDED ->
                    this.source.shieldedFeeCredits(ShieldedFeeKind.TRANSFER)?.let(::approximateCreditsFee)
                SendBalance.IDENTITY -> approximateCreditsFee(PLATFORM_TO_IDENTITY_FEE_ESTIMATE_CREDITS)
            }
            SendBalance.IDENTITY -> when (destinationKind) {
                // DPP carves the asset unlock's Core fee out of the withdrawn amount, so the
                // send withdraws it on top of the amount ([sendFromIdentity]): count it in the
                // fee, as Platform → Core does.
                SendBalance.CORE -> approximateCreditsFee(
                    Math.addExact(IDENTITY_TO_CORE_FEE_ESTIMATE_CREDITS, withdrawalCoreFeeCredits())
                )
                SendBalance.PLATFORM -> approximateCreditsFee(IDENTITY_TO_PLATFORM_FEE_ESTIMATE_CREDITS)
                SendBalance.SHIELDED, SendBalance.IDENTITY -> null
            }
        }

    /** An approximate (never exact) [FeeEstimate] of [credits], rounded up to whole duffs. */
    private fun approximateCreditsFee(credits: Long): FeeEstimate =
        FeeEstimate(Dash(ceilCreditsToDuffs(credits)), exact = false)

    /**
     * The Platform → Core fee [estimateFee] shows: the SDK withdrawal preflight's fee (the reads
     * [platformToCoreMaxDuffsOrNull] makes) rounded up to duffs, plus [withdrawalCoreFeeDuffs].
     * Null when no wallet is bound, the account cannot withdraw, or the preflight reports no fee;
     * throws when the read fails.
     */
    private suspend fun platformToCoreFeeDuffsOrNull(): Long? {
        val walletIdHex = source.boundWalletIdOrNull() ?: return null
        val preflight = source.platformWithdrawalPreflight(walletIdHex)
        if (!preflight.canWithdraw) return null
        val feeCredits = preflight.estimatedFeeCredits.takeIf { it > 0 } ?: return null
        return Math.addExact(ceilCreditsToDuffs(feeCredits), withdrawalCoreFeeDuffs())
    }

    /**
     * - Core → Core: the SDK's max-sendable L1 figure, GROSS of the fee: the send pays the
     *   recipient exactly that minus the fee reserve [estimateFee] shows ([sendCoreToCore]).
     *   Null (Max unavailable) unless it exceeds that reserve, so the confirmed recipient
     *   amount (amount − fee) is always positive.
     * - Core → Shielded: [coreToShieldedMaxDuffs] — from the asset-lock-eligible balance,
     *   less the L1 fee reserve and the shield pool fee.
     * - Core → Platform: [coreToPlatformMaxDuffsOrNull] — the same eligible balance less the
     *   L1 fee reserve and the Platform-fee margin.
     * - Shielded → *: the READY balance minus the single-note pool fee; a Max send also
     *   retries once with the exact deficit the note selection reports. Shielded → Core is
     *   what the RECIPIENT receives: that figure less [withdrawalCoreFeeDuffs], which the send
     *   withdraws on top (as for a typed amount). Null unless the gross (Max + Core fee)
     *   reaches DPP's [platformMinWithdrawalCredits], so the Max is at least
     *   [PLATFORM_MIN_WITHDRAWAL_AMOUNT_CREDITS] (1 000 duffs).
     * - Platform → Core: [platformToCoreMaxDuffsOrNull] — what the recipient receives from the
     *   largest withdrawal the send's input selection accepts (the first-sorting input keeps
     *   the SDK preflight's fee reserve; DPP carves the Core fee out of the withdrawal). The
     *   amount page treats it as the bound itself: unknown blocks Continue, never the balance.
     * - Platform → Identity: [platformToIdentityMaxDuffsOrNull] — the largest top-up whose
     *   first-sorting input keeps [PLATFORM_TOP_UP_FEE_RESERVE_CREDITS]; a bound like Core's.
     * - Everything else: null (no pre-send fee figure).
     */
    override suspend fun maxSendable(source: SendBalance, destinationKind: SendBalance): Dash? = try {
        when (source) {
            SendBalance.CORE -> when (destinationKind) {
                SendBalance.CORE -> withContext(ioDispatcher) { coreToCoreMaxDuffs() }?.let(::Dash)
                SendBalance.SHIELDED -> withContext(ioDispatcher) { coreToShieldedMaxDuffs() }?.let(::Dash)
                SendBalance.PLATFORM -> withContext(ioDispatcher) { coreToPlatformMaxDuffsOrNull() }?.let(::Dash)
                SendBalance.IDENTITY -> null
            }
            SendBalance.SHIELDED -> {
                val balance = this.source.observeShieldedBalance().first()
                val feeCredits = withContext(ioDispatcher) {
                    this@ExternalSendServiceImpl.source.shieldedFeeCredits(shieldedKindFor(destinationKind))
                }
                if (balance == null || feeCredits == null) {
                    null
                } else {
                    val max = balance - Dash(ceilCreditsToDuffs(feeCredits))
                    if (destinationKind == SendBalance.CORE) {
                        // What the recipient receives: the send withdraws it plus the Core fee.
                        // Offered only when that gross reaches DPP's minimum withdrawal, i.e. the
                        // recipient amount reaches PLATFORM_MIN_WITHDRAWAL_AMOUNT_CREDITS.
                        max.takeIf { it.duffs >= ceilCreditsToDuffs(platformMinWithdrawalCredits()) }
                            ?.let { it - Dash(withdrawalCoreFeeDuffs()) }
                    } else {
                        max.takeIf { it.isPositive }
                    }
                }
            }
            SendBalance.PLATFORM -> when (destinationKind) {
                SendBalance.CORE -> withContext(ioDispatcher) { platformToCoreMaxDuffsOrNull() }?.let(::Dash)
                SendBalance.IDENTITY -> withContext(ioDispatcher) { platformToIdentityMaxDuffsOrNull() }?.let(::Dash)
                SendBalance.SHIELDED, SendBalance.PLATFORM -> null
            }
            SendBalance.IDENTITY -> null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("external send: max sendable unreadable ({})", safeErrorSummary(e))
        null
    }

    /**
     * The Platform → Core Max from the same reads [sendPlatformToCore] makes (the bound wallet's
     * address balances, the SDK's minimum input and its withdrawal preflight fee), so the
     * Amount page allows exactly what the send selects inputs for ([platformToCoreMaxDuffs]).
     * Null when any of them is unknown or the account cannot withdraw; throws when a read fails.
     */
    private suspend fun platformToCoreMaxDuffsOrNull(): Long? {
        val walletIdHex = source.boundWalletIdOrNull() ?: return null
        val candidates = source.platformAddressBalances(walletIdHex)
        val minInput = source.platformMinInputCredits(walletIdHex).takeIf { it > 0 } ?: return null
        val preflight = source.platformWithdrawalPreflight(walletIdHex)
        if (!preflight.canWithdraw) return null
        val feeReserve = preflight.estimatedFeeCredits.takeIf { it > 0 } ?: return null
        return platformToCoreMaxDuffs(candidates, feeReserve, minInput)
    }

    /**
     * The Platform → Identity Max from the same reads the top-up makes (the bound wallet's
     * address balances and the SDK's minimum input), see [platformToIdentityMaxDuffs]. The
     * same for a managed and an external identity: both build the same transition. Null when
     * a figure is unknown; throws when a read fails.
     */
    private suspend fun platformToIdentityMaxDuffsOrNull(): Long? {
        val walletIdHex = source.boundWalletIdOrNull() ?: return null
        val candidates = source.platformAddressBalances(walletIdHex)
        val minInput = source.platformMinInputCredits(walletIdHex).takeIf { it > 0 } ?: return null
        return platformToIdentityMaxDuffs(candidates, minInput)
    }

    /**
     * The Core → Core Max (gross of the fee): the pooled max sendable, null when unknown, when
     * the Max fee reserve ([ExternalSendSource.coreMaxFeeReserveDuffs]) is unknown, or when the
     * balance less that reserve is below [CORE_PAYMENT_DUST_LIMIT_DUFFS] (Max unavailable — the
     * recipient would receive nothing, or an output peers do not relay). Throws when a read
     * fails.
     */
    private suspend fun coreToCoreMaxDuffs(): Long? {
        val pooled = source.observeCoreMaxSendableDuffs().first() ?: return null
        val reserve = source.coreMaxFeeReserveDuffs() ?: return null
        return pooled.takeIf { it - reserve >= CORE_PAYMENT_DUST_LIMIT_DUFFS }
    }

    /**
     * The Core → Shielded Max, mirroring the internal shield-from-wallet Max's source
     * ([ExternalSendSource.coreAssetLockEligibleDuffs]): eligible − the L1 asset-lock fee
     * reserve ([assetLockMaxFeeReserve], reserved up front) − the shield pool fee. Null when
     * any figure is unknown or the result is not positive. Throws when a read fails.
     */
    private suspend fun coreToShieldedMaxDuffs(): Long? {
        val eligible = source.coreAssetLockEligibleDuffs() ?: return null
        val utxoCount = source.spendableUtxoCount() ?: return null
        val feeCredits = source.shieldedFeeCredits(ShieldedFeeKind.TRANSFER) ?: return null
        val max = eligible - assetLockMaxFeeReserve(utxoCount).duffs - shieldPoolFeeDuffs(feeCredits)
        return max.takeIf { it > 0 }
    }

    /**
     * The Core → Platform Max: [coreToPlatformMaxDuffs] of the asset-lock-eligible balance,
     * null when a figure is unknown, the result is not positive, or it is below the Platform
     * minimum output. Throws when a read fails.
     */
    private suspend fun coreToPlatformMaxDuffsOrNull(): Long? {
        val eligible = source.coreAssetLockEligibleDuffs() ?: return null
        val utxoCount = source.spendableUtxoCount() ?: return null
        return coreToPlatformMaxDuffs(eligible, utxoCount)
            ?.takeIf { it >= ceilCreditsToDuffs(PLATFORM_MIN_OUTPUT_CREDITS) }
    }

    // ── Send ──────────────────────────────────────────────────────────

    override suspend fun send(
        source: SendBalance,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean,
        expectedWalletIdHex: String?,
        coreMaxFee: Dash?
    ): ExternalSendResult {
        // (1) Captured before anything can suspend.
        val coreSession = if (source == SendBalance.CORE && destination is SendDestination.Core) {
            this.source.currentCoreSession()
        } else {
            null
        }
        // (2) Single-flight.
        if (!inFlight.compareAndSet(false, true)) {
            log.warn("external send refused: another external send is in progress")
            return ExternalSendResult.NotSent(NotSentReason.IN_PROGRESS)
        }
        val result = try {
            withContext(ioDispatcher) {
                sendInner(source, destination, amount, isMax, coreSession, expectedWalletIdHex, coreMaxFee)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Every pre-submission step returns its own NotSent; an exception escaping here
            // came from a write path and may have submitted.
            log.error("external send {} → {} failed unclassified; outcome unknown ({})", source, kindOf(destination), safeErrorSummary(e))
            ExternalSendResult.MayHaveGoneThrough
        } finally {
            inFlight.set(false)
        }
        if (changesPlatformBalance(source, destination, result) { isHeldOwnPlatformDestination(destination) }) {
            requestPlatformResync()
        }
        return result
    }

    /**
     * Whether [destination] is a Platform address one of this process's self-payments holds
     * ([ExternalSendSource.heldSelfPaymentAddressHashes]). False when it is not, or cannot be
     * read: a credit not known to be ours stays on the ordinary sync cadence.
     */
    private fun isHeldOwnPlatformDestination(destination: SendDestination): Boolean {
        val platform = destination as? SendDestination.Platform ?: return false
        return try {
            val bytes = decodePlatformAddress(platform.address, network) ?: return false
            isReservedPlatformRow(this.source.heldSelfPaymentAddressHashes(), bytes.addressType, bytes.hash)
        } catch (e: Exception) {
            log.warn("own platform destination unreadable; no resync scheduled ({})", safeErrorSummary(e))
            false
        }
    }

    /** [onPlatformBalanceChanged], contained: a failing scheduler never changes a send's result. */
    private fun requestPlatformResync() {
        try {
            onPlatformBalanceChanged()
        } catch (e: Exception) {
            log.warn("platform address resync not scheduled ({})", safeErrorSummary(e))
        }
    }

    private suspend fun sendInner(
        source: SendBalance,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean,
        coreSession: WalletSession?,
        expectedWalletIdHex: String?,
        coreMaxFee: Dash?
    ): ExternalSendResult {
        val pair = "$source → ${kindOf(destination)}"
        if (!amount.isPositive) return notSent(pair, NotSentReason.GENERIC, "non-positive amount")
        // The destination must be a valid one of THIS network (the UI parsed it, but the
        // service does not trust that).
        if (!destinationValid(destination)) return notSent(pair, NotSentReason.GENERIC, "invalid destination")
        // The pair's static protocol minimum, the same rule the amount pages apply
        // ([minimumSendAmount]); the per-route checks below stay as well. A withdrawal to Core
        // whose minimum is unknown (the Core fee rate unreadable) is refused below, before the
        // write, by the rate check.
        val minimum = minimumSendAmount(source, balanceKindOf(destination))
        if (minimum != null && amount.isLessThan(minimum)) {
            return notSent(pair, NotSentReason.GENERIC, "below the minimum amount of the pair")
        }

        // (3) Engine ownership / flags, error-preserving.
        val committed = readOrNull("cutover state") { this.source.cutoverCommittedOrThrow() }
            ?: return notSent(pair, NotSentReason.GENERIC, "cutover state unreadable")
        if (!committed) return notSent(pair, NotSentReason.NOT_SUPPORTED, "cutover not committed")
        if (source == SendBalance.SHIELDED || destination is SendDestination.Shielded) {
            val shielded = readOrNull("shielded flag") { this.source.shieldedEnabledOrThrow() }
                ?: return notSent(pair, NotSentReason.GENERIC, "shielded flag unreadable")
            if (!shielded) return notSent(pair, NotSentReason.NOT_SUPPORTED, "shielded flag off")
        }

        // (4) The wallet the user confirmed with (captured by the caller without suspending)
        // must be the one bound now; every later check and write is pinned to it.
        val walletIdHex = expectedWalletIdHex
            ?: return notSent(pair, NotSentReason.GENERIC, "no SDK wallet captured at confirmation")
        if (!stillBound(pair, walletIdHex)) return ExternalSendResult.NotSent(NotSentReason.GENERIC)
        val ownIdentity = readOrNull("own identity") { Result.success(this.source.ownIdentityIdOrThrow()) }
            ?: return notSent(pair, NotSentReason.GENERIC, "identity record unreadable")
        val ownIdentityId = ownIdentity.getOrNull()
        val destinationIsOwnIdentity: Boolean? = when (destination) {
            // A Core or Platform top-up picks its SDK call by whether the SDK wallet manages
            // the identity; an identity transfer only needs to tell the user's own identity
            // (no self-transfer).
            is SendDestination.Identity -> if (source == SendBalance.CORE || source == SendBalance.PLATFORM) {
                decodeIdentityId(destination.identityIdBase58)?.let { target ->
                    readOrNull("managed identities") {
                        this.source.managedIdentityIds(walletIdHex).any { it.contentEquals(target) }
                    }
                }
            } else {
                ownIdentityId?.let { decodeIdentityId(it) }?.let { own ->
                    decodeIdentityId(destination.identityIdBase58)?.contentEquals(own)
                }
            }
            else -> null
        }
        val support = externalSendSupport(source, destination, ownIdentityId != null, destinationIsOwnIdentity)
        if (support != SendSupport.SUPPORTED) {
            return notSent(pair, NotSentReason.NOT_SUPPORTED, "pair not supported ($support)")
        }
        // Core / Platform → Identity pick the managed top-up or the external one by the managed
        // set: unreadable is unknown, never "someone else's".
        val topUpOfManaged: Boolean? =
            if ((source == SendBalance.CORE || source == SendBalance.PLATFORM) && destination is SendDestination.Identity) {
                destinationIsOwnIdentity
                    ?: return notSent(pair, NotSentReason.GENERIC, "managed identities unreadable")
            } else {
                null
            }

        // The identity source must be one this wallet manages (it signs with its keys).
        val ownIdentityBytes: ByteArray? = if (source == SendBalance.IDENTITY) {
            val own = ownIdentityId?.let(::decodeIdentityId)
                ?: return notSent(pair, NotSentReason.GENERIC, "malformed own identity id")
            val managed = readOrNull("managed identities") {
                this.source.managedIdentityIds(walletIdHex).any { it.contentEquals(own) }
            } ?: return notSent(pair, NotSentReason.GENERIC, "managed identities unreadable")
            if (!managed) return notSent(pair, NotSentReason.NOT_SUPPORTED, "own identity not managed by the SDK wallet")
            own
        } else {
            null
        }

        // Unit conversions, before anything is submitted.
        val amountCredits = try {
            dashToCredits(amount)
        } catch (e: ArithmeticException) {
            return notSent(pair, NotSentReason.GENERIC, "amount out of range")
        }
        // A withdrawal to Core pays the SDK's Core fee rate, which sizes its gross amount and
        // which the withdrawal submits: unreadable is unknown, never a guessed rate. Read here,
        // before anything is selected or signed (an exception escaping a write path is
        // MayHaveGoneThrough); later reads in this process return the same cached rate.
        if (source != SendBalance.CORE && destination is SendDestination.Core) {
            WithdrawalCoreFeeRate.duffsPerByteOrNull()
                ?: return notSent(pair, NotSentReason.GENERIC, "withdrawal Core fee rate unreadable")
        }

        // (5)+(6) The one write.
        return when (source) {
            SendBalance.CORE ->
                sendFromCore(
                    pair,
                    walletIdHex,
                    destination,
                    amount,
                    amountCredits,
                    isMax,
                    coreSession,
                    coreMaxFee,
                    topUpOfManaged
                )
            SendBalance.SHIELDED -> sendFromShielded(pair, walletIdHex, destination, amount, isMax)
            SendBalance.PLATFORM ->
                sendFromPlatform(pair, walletIdHex, destination, amount, amountCredits, topUpOfManaged)
            SendBalance.IDENTITY -> sendFromIdentity(
                pair,
                walletIdHex,
                checkNotNull(ownIdentityBytes) { "identity source without its id" },
                destination,
                amount,
                amountCredits
            )
        }
    }

    private suspend fun sendFromCore(
        pair: String,
        walletIdHex: String,
        destination: SendDestination,
        amount: Dash,
        amountCredits: Long,
        isMax: Boolean,
        coreSession: WalletSession?,
        coreMaxFee: Dash?,
        destinationIsManagedIdentity: Boolean?
    ): ExternalSendResult {
        return when (destination) {
            is SendDestination.Core ->
                sendCoreToCore(pair, walletIdHex, destination, amount, isMax, coreSession, coreMaxFee)
            is SendDestination.Shielded -> sendCoreToShielded(pair, walletIdHex, destination, amount)
            is SendDestination.Identity -> {
                val managed = destinationIsManagedIdentity
                    ?: return notSent(pair, NotSentReason.GENERIC, "managed identities unreadable")
                if (!managed) return sendCoreToExternalIdentity(pair, walletIdHex, destination, amount)
                // The top-up marks no submission point of its own: from its start a wipe that
                // cancels it leaves the outcome unknown.
                val result = submitUnderWipeBarrier(pair, walletIdHex) { mark ->
                    mark.submitting()
                    this.source.coreTopUpIdentity(destination.identityIdBase58, amount.duffs)
                }
                // A lock that may be on the network is completed by the recovery drain, as the
                // own top-up worker and the external top-up schedule it.
                if (result is SdkWriteResult.Ambiguous) scheduleTopUpRecoveryBestEffort(pair)
                when (result) {
                    // The resume gate completed an earlier, unfinished top-up of this
                    // identity instead: this request was not executed (no new lock).
                    is SdkWriteResult.Broadcast -> if (result.value.resumedEarlier) {
                        notSent(pair, NotSentReason.EARLIER_TOP_UP_COMPLETED, "an earlier top-up was completed instead")
                    } else {
                        ExternalSendResult.Sent(displayTxIdOrNull(result.value.lockTxIdDisplayHexOrNull))
                    }
                    else -> mapWrite(pair, result)
                }
            }
            is SendDestination.Platform -> sendCoreToPlatform(pair, walletIdHex, destination, amount, amountCredits)
        }
    }

    /**
     * Core → an identity this wallet does not manage
     * ([ExternalSendSource.coreTopUpExternalIdentity], platform#5931). Rust records the
     * recipient on the lock's row before broadcasting it, so the SDK's tracked locks are the
     * resume record; nothing is persisted here.
     * 1. Resume gate: an unresolved lock recording this identity (an earlier send interrupted
     *    after its lock was built) is resumed ([ExternalSendSource.resumeTopUpToRecordedRecipient])
     *    instead of building a second one, and this request is not executed
     *    ([NotSentReason.EARLIER_TOP_UP_COMPLETED]). A lock Platform rejects as already consumed
     *    answers this request the same way, unless it was already known stale
     *    ([isKnownStaleWhenConsumed]: "recovered from chain" before the resume and when the send
     *    began), which is skipped. A lock list that cannot be read refuses the send: it cannot
     *    prove no lock exists.
     * 2. Otherwise one fresh build under the fresh-funding hold. A failure classified as
     *    pre-broadcast ([classifyBroadcastFailure]; `NotFound` for an identity Platform does not
     *    have) is Not sent only when the SDK did not report the lock built and the lock list,
     *    read again, holds no new lock for this identity ([classifyExternalTopUpFailure]). A
     *    built lock, or a list that cannot be read, may have gone through: that lock is resumed
     *    by the next send here or by the recovery drain ([SdkTopUpRecoveryService]), never
     *    rebuilt.
     * Both steps run with no recovery drain pass in progress
     * ([ExternalSendSource.excludingTopUpRecovery]): a drain cannot consume the lock step 1
     * found before step 1 resumes it. A send made after a drain completed an earlier lock (or
     * after the SDK recorded one "recovered from chain") is a new request and builds its own
     * lock.
     */
    private suspend fun sendCoreToExternalIdentity(
        pair: String,
        walletIdHex: String,
        destination: SendDestination.Identity,
        amount: Dash
    ): ExternalSendResult {
        val identityId = decodeIdentityId(destination.identityIdBase58)
            ?: return notSent(pair, NotSentReason.GENERIC, "invalid identity id")
        // Broadcast(true): an earlier lock was resumed instead; Broadcast(false): this top-up.
        val result: SdkWriteResult<Boolean> = submitUnderWipeBarrier(pair, walletIdHex) { mark ->
            // The locks open when this request began, read before waiting for a drain pass: a
            // pass already running may complete one of them while this request waits, and that
            // lock answers this request as much as one still open would.
            val openAtStart = try {
                this.source.unresolvedExternalTopUpLocks(walletIdHex, identityId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@submitUnderWipeBarrier SdkWriteResult.NotBroadcast("resume-gate lookup failed", e)
            }
            // The lookup and the resume-or-build it decides run with no recovery drain in
            // between: a drain consuming the lock found here would otherwise leave this send
            // building a second lock for a request that lock answers.
            this.source.excludingTopUpRecovery {
                resumeOrBuildExternalTopUp(pair, walletIdHex, identityId, amount, mark, openAtStart)
            }
        }
        return when (result) {
            is SdkWriteResult.Broadcast -> if (result.value) {
                notSent(pair, NotSentReason.EARLIER_TOP_UP_COMPLETED, "an earlier top-up was completed instead")
            } else {
                log.info("external send {}: sent", pair)
                ExternalSendResult.Sent(null)
            }
            else -> mapWrite(pair, result)
        }
    }

    /** [scheduleTopUpRecovery], best-effort: a failed enqueue never changes the send's outcome. */
    private fun scheduleTopUpRecoveryBestEffort(pair: String) {
        try {
            scheduleTopUpRecovery()
        } catch (e: Exception) {
            log.warn("external send {}: could not schedule top-up recovery ({})", pair, safeErrorSummary(e))
        }
    }

    /**
     * [sendCoreToExternalIdentity]'s resume gate and build, run under
     * [ExternalSendSource.excludingTopUpRecovery]. Broadcast(true): an earlier lock was resumed
     * instead; Broadcast(false): this top-up.
     */
    private suspend fun resumeOrBuildExternalTopUp(
        pair: String,
        walletIdHex: String,
        identityId: ByteArray,
        amount: Dash,
        mark: SubmissionMark,
        openAtStart: List<TrackedAssetLock>
    ): SdkWriteResult<Boolean> {
        // The recovery drain worker, scheduled once before the first resume or build: should this
        // process die mid-call, or the call end "may have gone through", it completes the lock. It
        // waits for this request's exclusion to end before draining. Best-effort: a failed
        // enqueue never changes this request.
        var recoveryScheduled = false
        fun scheduleRecoveryOnce() {
            if (recoveryScheduled) return
            recoveryScheduled = true
            scheduleTopUpRecoveryBestEffort(pair)
        }
        val earlier = try {
            this.source.unresolvedExternalTopUpLocks(walletIdHex, identityId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SdkWriteResult.NotBroadcast("resume-gate lookup failed", e)
        }
        // A lock open when this request began and gone now left the list while this request
        // waited for a drain pass ([leftLockOutcome]); nothing is built in any case. Consumed:
        // that earlier top-up completed and answers this request, as the gate below would have.
        // Refunded, or still open but no longer offered: Not sent. No row, another status or an
        // unreadable one: whether it paid is unknown, so it may have gone through. "Not sent"
        // there would let the next send build a second lock while this one may have been
        // credited.
        val stillOpen = earlier.mapTo(HashSet()) { it.outPointKey() }
        val left = openAtStart.filter { it.outPointKey() !in stillOpen }
        if (left.isNotEmpty()) {
            val outcomes = left.map { lock ->
                try {
                    leftLockOutcome(this.source.trackedAssetLockStatus(walletIdHex, lock.outPointKey()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("external send {}: top-up lock status unreadable ({})", pair, safeErrorSummary(e))
                    leftLockOutcome(null, unreadable = true)
                }
            }
            return when {
                LeftLockOutcome.COMPLETED in outcomes -> {
                    log.info("external send {}: an earlier top-up lock was completed while this send waited", pair)
                    SdkWriteResult.Broadcast(true)
                }
                LeftLockOutcome.UNKNOWN in outcomes -> SdkWriteResult.Ambiguous(
                    IllegalStateException("an earlier top-up lock left the open list with an unknown outcome")
                )
                else -> SdkWriteResult.NotBroadcast("an earlier top-up lock left the open list unconsumed")
            }
        }
        val statusAtStart = openAtStart.associate { it.outPointKey() to it.status }
        for (lock in earlier) {
            mark.submitting()
            scheduleRecoveryOnce()
            try {
                this.source.resumeTopUpToRecordedRecipient(walletIdHex, lock)
                return SdkWriteResult.Broadcast(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isAlreadyConsumed(e)) return classifyBroadcastFailure(e)
                // [lock] is the snapshot read before this resume. Not known stale: this rejection
                // is the first anyone learns that lock completed (a submission whose result was
                // lost), or a drain learned it while this request waited. The earlier top-up
                // answers this request: nothing is built.
                if (!lock.isKnownStaleWhenConsumed(statusAtStart[lock.outPointKey()])) {
                    log.info("external send {}: an earlier top-up lock had already completed", pair)
                    return SdkWriteResult.Broadcast(true)
                }
                log.info("external send {}: a known stale top-up lock was already consumed; skipped", pair)
            }
        }
        // A NEW lock below Platform's top-up minimum would be broadcast and then rejected;
        // checked only after the resume gate, which completes an earlier lock at any amount.
        if (amount.duffs < CORE_MIN_IDENTITY_TOP_UP_DUFFS) {
            return SdkWriteResult.NotBroadcast(BELOW_IDENTITY_TOP_UP_MINIMUM_REASON)
        }
        if (readOrNull("L1 funding gate") { this.source.coreFundingGateOpen() } != true) {
            return SdkWriteResult.NotBroadcast(L1_FUNDING_GATE_CLOSED_REASON)
        }
        val knownLocks = earlier.mapTo(HashSet()) { it.outPointKey() }
        // Set from the SDK's worker thread when the lock is built (platform#5933).
        val lockBuilt = AtomicBoolean(false)
        return try {
            scheduleRecoveryOnce()
            this.source.withFreshCoreFunding {
                mark.submitting()
                this.source.coreTopUpExternalIdentity(walletIdHex, identityId, amount.duffs) {
                    lockBuilt.set(true)
                }
            }?.let { SdkWriteResult.Broadcast(false) }
                ?: SdkWriteResult.NotBroadcast(L1_PENDING_PAYMENT_UNPROTECTED_REASON)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            classifyExternalTopUpFailure(e, lockBuilt.get()) {
                noNewExternalTopUpLock(pair, walletIdHex, identityId, knownLocks)
            }
        } catch (e: LinkageError) {
            // The same signals as any other failure: Not sent only when neither the build
            // callback nor the lock list, read again, shows a lock built for this identity.
            if (!lockBuilt.get() && noNewExternalTopUpLock(pair, walletIdHex, identityId, knownLocks)) {
                SdkWriteResult.NotBroadcast("native library unavailable", e)
            } else {
                SdkWriteResult.Ambiguous(e)
            }
        }
    }

    /**
     * The outcome of a failed `topUpExternalIdentityFromCore` (platform#5933 contract):
     * - [DashSdkError.PlatformWallet.AssetLockAbandonedBeforeSend] (code 93: the built lock's
     *   row could not be stored, the lock was removed and its inputs released) and
     *   [DashSdkError.PlatformWallet.TransactionBroadcastRejected] (Core definitively rejected
     *   the lock, removed and released) sent nothing, whether or not the lock was built;
     * - any other failure the classifier calls pre-broadcast is Not sent only when no lock was
     *   built: the build callback did not run ([lockBuilt]) AND the tracked locks, read again
     *   ([noNewLock]), hold no new one for the identity. The re-read stays because a failure of
     *   Rust's handback class can follow a completed payment with no callback;
     * - everything else keeps its class (Ambiguous is never retried).
     */
    private suspend fun classifyExternalTopUpFailure(
        e: Exception,
        lockBuilt: Boolean,
        noNewLock: suspend () -> Boolean
    ): SdkWriteResult<Nothing> = when {
        e is DashSdkError.PlatformWallet.AssetLockAbandonedBeforeSend ->
            SdkWriteResult.NotBroadcast("asset lock abandoned before send", e)
        e is DashSdkError.PlatformWallet.TransactionBroadcastRejected ->
            SdkWriteResult.NotBroadcast("asset lock rejected by Core before reaching the network", e)
        else -> when (val classified = classifyBroadcastFailure(e)) {
            is SdkWriteResult.NotBroadcast -> if (!lockBuilt && noNewLock()) classified else SdkWriteResult.Ambiguous(e)
            else -> classified
        }
    }

    /**
     * After a failed external Core top-up: true only when the SDK's tracked locks, read again,
     * hold no lock for [identityId] beyond [knownLocks] — no lock was built. False when one
     * was (it may be on the network) or the list cannot be read (unknown).
     */
    private suspend fun noNewExternalTopUpLock(
        pair: String,
        walletIdHex: String,
        identityId: ByteArray,
        knownLocks: Set<String>
    ): Boolean {
        val now = readOrNull("tracked top-up locks") { this.source.unresolvedExternalTopUpLocks(walletIdHex, identityId) }
            ?: return false
        val built = now.any { it.outPointKey() !in knownLocks }
        if (built) log.warn("external send {}: the top-up failed after its lock was built", pair)
        return !built
    }

    /**
     * `fundFromAssetLockExternal`: lock `amount + margin` ([platformFundingLockDuffs]), pay the
     * payee exactly [amountCredits], the remainder (fee payer) to one of the wallet's own
     * Platform addresses. The SDK's resume contract is honoured in order:
     * 1. the recipients are persisted ([PlatformFundingStore.write]) BEFORE the call — a failed
     *    write sends nothing — and at most one record is pending (a second send is refused);
     * 2. `onAssetLockBuilt` records the lock's outpoint against them, durably, before the lock
     *    is broadcast;
     * 3. the record is cleared on success, and when no lock was built and the call provably
     *    sent nothing (NotSent). Once the lock was built any failure keeps the record (the
     *    [resumePendingPlatformFunding] sweep pays the same payee) and is never NotSent.
     */
    private suspend fun sendCoreToPlatform(
        pair: String,
        walletIdHex: String,
        destination: SendDestination.Platform,
        amount: Dash,
        amountCredits: Long
    ): ExternalSendResult {
        val to = decodePlatformAddress(destination.address, network)
            ?: return notSent(pair, NotSentReason.GENERIC, "invalid platform address")
        if (to.addressType != 0) return notSent(pair, NotSentReason.NOT_SUPPORTED, "P2SH platform address")
        if (amountCredits < PLATFORM_MIN_OUTPUT_CREDITS) {
            return notSent(pair, NotSentReason.GENERIC, "below the platform minimum output")
        }
        val lockDuffs = try {
            platformFundingLockDuffs(amount.duffs)
        } catch (e: ArithmeticException) {
            return notSent(pair, NotSentReason.GENERIC, "amount out of range")
        }
        val pending = try {
            platformFundingStore.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("external send {}: pending platform funding unreadable; not sent ({})", pair, safeErrorSummary(e))
            return ExternalSendResult.NotSent(NotSentReason.GENERIC)
        }
        if (pending != null) {
            return notSent(pair, NotSentReason.PAYMENT_STILL_CONFIRMING, "an earlier Core → Platform send is pending")
        }
        val gateOpen = readOrNull("L1 funding gate") { this.source.coreFundingGateOpen() }
        if (gateOpen != true) return notSent(pair, NotSentReason.NOT_SYNCED, "L1 funding gate closed")
        // The completion-unconfirmed records' addresses can still be credited by a retry: never
        // the remainder, and Receive skips them the same way. The pending slot is empty here.
        val remainder = readOrNull("own platform address") {
            val reserved = reservedPlatformAddressHashes(null, platformFundingStore.readCompletionUnconfirmed())
            this.source.ownPlatformRemainderAddress(walletIdHex, to.hash, reserved)
        } ?: return notSent(pair, NotSentReason.GENERIC, "no own platform address for the remainder")
        val record = try {
            PendingPlatformFunding(newFundingId(), walletIdHex, lockDuffs, to, amountCredits, remainder, outPointHex = null)
        } catch (e: IllegalArgumentException) {
            return notSent(pair, NotSentReason.GENERIC, "malformed funding record")
        }
        // Under the wallet-wipe barrier from the record's write to its last update, so a Reset
        // Wallet waits for all of it and its config clear can never be undone by a write of
        // this record afterwards. The fresh-funding hold inside nests in this one.
        return fundingSelection.withSharedSubmission(
            refused = { notSent(pair, NotSentReason.GENERIC, "a wallet wipe is under way") },
            cancelled = { e, submitted ->
                mapWrite(pair, wipeCancelledWriteResult("external send $pair", null, e, submitted))
            }
        ) { mark -> fundPlatformUnderWipeBarrier(pair, walletIdHex, record, mark) }
    }

    /** [sendCoreToPlatform] from the record's write on, under the wipe barrier ([mark]). */
    private suspend fun fundPlatformUnderWipeBarrier(
        pair: String,
        walletIdHex: String,
        record: PendingPlatformFunding,
        mark: SubmissionMark
    ): ExternalSendResult {
        try {
            platformFundingStore.write(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("external send {}: could not persist the recipients; not sent ({})", pair, safeErrorSummary(e))
            return ExternalSendResult.NotSent(NotSentReason.GENERIC)
        }

        // From here the record exists: every path below either clears it (provably nothing
        // built) or leaves it for the sweep.
        val builtOutPoint = AtomicReference<String?>(null)
        val outcome: SdkWriteResult<Unit> = if (!stillBound(pair, walletIdHex)) {
            SdkWriteResult.NotBroadcast("the bound wallet changed")
        } else {
            try {
                this.source.withFreshCoreFunding {
                    mark.submitting()
                    this.source.fundPlatformExternal(record) { outPointHex ->
                        // SDK thread, before broadcast: short, no SDK calls, never throws.
                        builtOutPoint.set(outPointHex)
                        try {
                            platformFundingStore.writeBlocking(record.withOutPoint(outPointHex))
                        } catch (e: Exception) {
                            // Accepted risk: if the process also dies before
                            // ensureOutPointRecorded, a no-outpoint record remains. The sweep
                            // keeps it (unknown ≠ unbuilt), and it blocks new Core → Platform
                            // sends until resolved. Two failures in a row; rare.
                            log.error("external send {}: could not record the lock outpoint, retried after the call ({})", pair, safeErrorSummary(e))
                        }
                        seedPlatformLockKind(pair, outPointHex)
                    }
                }?.let { SdkWriteResult.Broadcast(Unit) }
                    ?: SdkWriteResult.NotBroadcast(L1_PENDING_PAYMENT_UNPROTECTED_REASON)
            } catch (e: CancellationException) {
                // A built lock keeps its record; make its outpoint durable before unwinding.
                builtOutPoint.get()?.let { outPoint ->
                    withContext(NonCancellable) { ensureOutPointRecorded(pair, record, outPoint) }
                }
                throw e
            } catch (e: Exception) {
                classifyBroadcastFailure(e)
            } catch (e: LinkageError) {
                SdkWriteResult.NotBroadcast("native library unavailable", e)
            }
        }

        val outPointHex = builtOutPoint.get()
        if (outPointHex == null) {
            // onAssetLockBuilt never fired: no lock was built, so nothing was broadcast.
            return when (outcome) {
                is SdkWriteResult.NotBroadcast -> {
                    clearPlatformFunding(pair, record.id)
                    mapWrite(pair, outcome)
                }
                is SdkWriteResult.Broadcast -> {
                    clearPlatformFunding(pair, record.id)
                    log.info("external send {}: sent", pair)
                    ExternalSendResult.Sent(null)
                }
                // Kept: the sweep clears it once no unconsumed funding lock exists.
                is SdkWriteResult.Ambiguous -> mapWrite(pair, outcome)
            }
        }
        if (outcome is SdkWriteResult.Broadcast) {
            clearPlatformFunding(pair, record.id)
            log.info("external send {}: sent", pair)
            // The lock's txid is the display-hex part of `<display txid>:<vout>`.
            return ExternalSendResult.Sent(displayTxIdOrNull(outPointHex.substringBefore(':')))
        }
        // The lock was built (and may be on the network): never NotSent. Make sure the
        // outpoint is durable even if the callback's write failed; the sweep pays the payee.
        ensureOutPointRecorded(pair, record, outPointHex)
        log.warn(
            "external send {}: lock built, funding not confirmed ({}: {}) — may have gone through; resumed automatically",
            pair,
            outcome.javaClass.simpleName,
            safeErrorSummary((outcome as? SdkWriteResult.NotBroadcast)?.cause ?: (outcome as? SdkWriteResult.Ambiguous)?.cause)
        )
        return ExternalSendResult.MayHaveGoneThrough
    }

    /**
     * Seed [AssetLockKind.PLATFORM] for the lock [outPointHex] (`<display txid>:<vout>`;
     * the txid part is already the resolver's display-hex key). Best-effort and never
     * throws: it runs on the SDK's `onAssetLockBuilt` thread, and a miss only delays the
     * "Platform" label until the SDK's durable funding type is readable.
     */
    private fun seedPlatformLockKind(pair: String, outPointHex: String) {
        try {
            outPointHex.substringBefore(':')
                .takeIf { it.length == 64 }
                ?.let { seedAssetLockKind(it, AssetLockKind.PLATFORM) }
        } catch (e: Exception) {
            log.warn("external send {}: lock kind seed failed; the row may momentarily read Internal ({})", pair, safeErrorSummary(e))
        }
    }

    /** Re-record [outPointHex] against [record] unless the store already holds exactly that. */
    private suspend fun ensureOutPointRecorded(pair: String, record: PendingPlatformFunding, outPointHex: String) {
        try {
            val stored = platformFundingStore.read()
            if (stored == null || stored.id != record.id || stored.outPointHex != outPointHex) {
                platformFundingStore.write(record.withOutPoint(outPointHex))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("external send {}: could not record the lock outpoint; the lock cannot be resumed automatically ({})", pair, safeErrorSummary(e))
        }
    }

    private suspend fun clearPlatformFunding(pair: String, id: String) {
        try {
            platformFundingStore.clear(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Left behind: the sweep clears it (no lock, or a consumed one).
            log.warn("external send {}: could not clear the pending platform funding ({})", pair, safeErrorSummary(e))
        }
    }

    // ── Core → Platform resume ────────────────────────────────────────

    override suspend fun resumePendingPlatformFunding(): Int = try {
        // A completed Core → Platform funding changed the Platform-address balance.
        withContext(ioDispatcher) { resumePendingPlatformFundingInner() }
            .also { resumed -> if (resumed > 0) requestPlatformResync() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("pending platform funding sweep failed; retried on the next trigger ({})", safeErrorSummary(e))
        0
    }

    /**
     * The sweep. It owns the record only while it holds [inFlight] (a running [send] may have
     * just written a record whose lock is not built yet), and acts only for the bound wallet.
     * - No outpoint: clear when the SDK has no unconsumed Platform-address funding lock of the
     *   wallet (the build never happened, or its lock is done); otherwise keep it — that lock
     *   cannot be attributed by amount or timing. The locks of completion-unconfirmed records
     *   are not counted: each is attributed, by outpoint, to its own earlier record (they stay
     *   non-terminal in the SDK, so counting them would keep this record, and block every
     *   later send, for good). Their set unreadable: keep (fail closed).
     * - Outpoint, lock Consumed: done, clear.
     * - Outpoint, lock not tracked: keep (nothing to resume, nothing to prove it never went out).
     * - Outpoint, lock not Consumed: resume with exactly the persisted recipients, at most
     *   [MAX_PLATFORM_RESUME_ATTEMPTS_PER_PROCESS] times per process; clear only on success,
     *   which the SDK returns only with the funding's proved address balances. Every failure
     *   keeps the record, including the typed unconfirmed outcome ([isSubmissionOutcomeUnconfirmed]:
     *   a later sweep resubmits the same transition and the SDK proves its result) and the
     *   unauthenticated already-consumed answer ([isAssetLockAlreadyConsumed]). While the
     *   record is pending, a new Core → Platform send is refused as
     *   [NotSentReason.PAYMENT_STILL_CONFIRMING].
     * - Already-consumed answer (iOS `completionUnconfirmed`): the record is moved, marked, to
     *   the store's completion-unconfirmed set ([PlatformFundingStore.markCompletionUnconfirmed]),
     *   in one transaction — never deleted, since the answer proves nothing. From there it is
     *   not resumed automatically (in this process or any later one) and does not block a new
     *   Core → Platform send; it is kept for an explicit retry. If the move cannot be written
     *   the record stays pending (still blocking) and is not retried again in this process.
     */
    private suspend fun resumePendingPlatformFundingInner(): Int {
        val first = try {
            platformFundingStore.read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("pending platform funding unreadable or malformed; kept, not resumed ({})", safeErrorSummary(e))
            return 0
        } ?: return 0
        if (!inFlight.compareAndSet(false, true)) {
            log.info("pending platform funding {}: an external send is running; sweep skipped", first.id)
            return 0
        }
        try {
            // Re-read as the owner: the send that held [inFlight] may have changed it.
            val record = platformFundingStore.read() ?: return 0
            if (record.completionUnconfirmed) {
                // Never resumed automatically (the store keeps such records out of this slot).
                log.warn("pending platform funding {}: completion unconfirmed; not resumed automatically", record.id)
                return 0
            }
            val committed = readOrNull("cutover state") { this.source.cutoverCommittedOrThrow() }
            if (committed != true) return 0
            val bound = readOrNull("bound wallet") { this.source.boundWalletIdOrNull() }
            if (bound == null || !bound.equals(record.walletIdHex, ignoreCase = true)) {
                log.warn("pending platform funding {}: not of the bound wallet; kept", record.id)
                return 0
            }
            val outPointHex = record.outPointHex
            if (outPointHex == null) {
                // A failed outpoint write plus process death before ensureOutPointRecorded
                // lands here with the lock open: kept below, and it blocks new Core → Platform
                // sends until resolved. Rare (two failures in a row); accepted.
                val unconfirmedOutPoints = try {
                    platformFundingStore.readCompletionUnconfirmed()
                        .filter { it.walletIdHex.equals(record.walletIdHex, ignoreCase = true) }
                        .mapNotNullTo(HashSet()) { it.outPointHex }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("pending platform funding {}: completion-unconfirmed records unreadable; kept ({})", record.id, safeErrorSummary(e))
                    return 0
                }
                val unconsumed = readOrNull("address funding locks") {
                    this.source.hasUnconsumedAddressFundingLocks(record.walletIdHex, unconfirmedOutPoints)
                } ?: return 0
                if (unconsumed) {
                    log.warn("pending platform funding {}: no outpoint recorded and a funding lock is open; kept", record.id)
                } else {
                    platformFundingStore.clear(record.id)
                    log.info("pending platform funding {}: no lock was left open; cleared", record.id)
                }
                return 0
            }
            val status = try {
                this.source.trackedAssetLockStatus(record.walletIdHex, outPointHex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("pending platform funding {}: lock status unreadable; kept ({})", record.id, safeErrorSummary(e))
                return 0
            }
            if (status == null) {
                log.warn("pending platform funding {}: the SDK does not track its lock; kept", record.id)
                return 0
            }
            if (status == ASSET_LOCK_STATUS_CONSUMED) {
                platformFundingStore.clear(record.id)
                log.info("pending platform funding {}: lock consumed; cleared", record.id)
                return 0
            }
            val attempts = platformResumeAttempts.getOrDefault(record.id, 0)
            if (attempts >= MAX_PLATFORM_RESUME_ATTEMPTS_PER_PROCESS) {
                log.warn("pending platform funding {}: {} attempts this process; retried on the next start", record.id, attempts)
                return 0
            }
            platformResumeAttempts[record.id] = attempts + 1
            // Under the wallet-wipe barrier, with the wallet re-checked inside it: a Reset Wallet
            // waits for the resume and its record updates, and one under way refuses it. Either
            // way the record is kept (the wipe clears it with the wallet's configs).
            return fundingSelection.withSharedSubmission(
                refused = {
                    log.info("pending platform funding {}: a wallet wipe is under way; kept", record.id)
                    0
                },
                cancelled = { _, _ ->
                    log.warn("pending platform funding {}: a wallet wipe cancelled the resume; kept", record.id)
                    0
                }
            ) { mark -> resumePlatformFundingUnderWipeBarrier(record, attempts + 1, mark) }
        } finally {
            inFlight.set(false)
        }
    }

    /** One resume of [record] (attempt [attempt]), under the wipe barrier ([mark]). */
    private suspend fun resumePlatformFundingUnderWipeBarrier(
        record: PendingPlatformFunding,
        attempt: Int,
        mark: SubmissionMark
    ): Int {
        if (!stillBound("Core → Platform resume", record.walletIdHex)) return 0
        try {
            mark.submitting()
            this.source.resumePlatformFundingExternal(record)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Every failure keeps the record: only a proven completion (the call's success, or
            // the SDK's Consumed status) clears it. The exception is not logged for the two
            // typed answers below: their message embeds an unproven SDK diagnostic.
            if (isSubmissionOutcomeUnconfirmed(e)) {
                // Submitted, result unproven — e.g. Tenderdash's "tx already exists in cache"
                // for the identical transition, after which the SDK's wait for its proved
                // result failed (dashpay/platform#5556). The next sweep submits the same bytes
                // again and the SDK waits again; DAPI answers that wait with the committed
                // transition and its proof, which completes the resume and clears the record.
                log.warn(
                    "pending platform funding {}: submitted, outcome unproven ({}, attempt {}); kept, re-checked on the next sweep",
                    record.id,
                    e.javaClass.simpleName,
                    attempt
                )
            } else if (isAssetLockAlreadyConsumed(e)) {
                // Unauthenticated (the SDK documents that completion must not be inferred from
                // it), and no proved query shows whether an asset lock is spent
                // (dashpay/platform#5823 refuses AddressFundingFromAssetLock for that reason).
                // As iOS: completion unconfirmed — kept for an explicit retry, but no longer
                // resumed automatically (Platform would only repeat it) and no longer blocking
                // a new send. Not retried again in this process either way.
                platformResumeAttempts[record.id] = MAX_PLATFORM_RESUME_ATTEMPTS_PER_PROCESS
                try {
                    platformFundingStore.markCompletionUnconfirmed(record.id)
                    log.warn(
                        "pending platform funding {}: Platform reports the lock already consumed, unproven; " +
                            "kept as completion unconfirmed",
                        record.id
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn(
                        "pending platform funding {}: Platform reports the lock already consumed, unproven; " +
                            "could not mark it, kept pending ({})",
                        record.id,
                        safeErrorSummary(e)
                    )
                }
            } else {
                log.warn("pending platform funding {}: resume failed (attempt {}); kept ({})", record.id, attempt, safeErrorSummary(e))
            }
            return 0
        } catch (e: LinkageError) {
            log.warn("pending platform funding {}: native library unavailable; kept ({})", record.id, safeErrorSummary(e))
            return 0
        }
        platformFundingStore.clear(record.id)
        log.info("pending platform funding {}: resumed and consumed", record.id)
        return 1
    }

    /**
     * Every Core → Core send, a Max included, is an ordinary payment of a fixed amount
     * ([ExternalSendSource.sendCore]): the recipient output is exactly that amount, the fee is
     * on top and the change returns to the wallet. There is no drain, so the recipient never
     * receives more than the confirm sheet showed.
     *
     * A Max confirms the gross max sendable ([amount], [coreToCoreMaxDuffs]) and the confirm
     * sheet shows the recipient receiving `amount − fee` ([ExternalSendConfirm.recipientAmount]),
     * the fee being the reserve [estimateFee] gave it ([coreMaxFee]). Exactly that recipient
     * figure is paid. The reserve is the fee of spending every coin a payment can spend, with a
     * change output ([ExternalSendSource.coreMaxFeeReserveDuffs]), so while the balance is
     * unchanged the payment funds; the unused part comes back as change, or goes to the fee
     * when it would be dust. Funds that arrive after the checks below come back as change;
     * funds that leave make the build short, which the funnel refuses before broadcast
     * (NotSent).
     *
     * Before that, a Max is refused with nothing spent when [coreMaxFee] is missing or leaves
     * the recipient less than [CORE_PAYMENT_DUST_LIMIT_DUFFS] (the sheet allowed no Confirm), when the SDK's
     * max-sendable figure no longer equals [amount] (BALANCE_CHANGED), and while the wallet
     * holds app-locked (CrowdNode) outputs, which a payment of nearly the whole balance would
     * spend.
     */
    private suspend fun sendCoreToCore(
        pair: String,
        walletIdHex: String,
        destination: SendDestination.Core,
        amount: Dash,
        isMax: Boolean,
        coreSession: WalletSession?,
        coreMaxFee: Dash?
    ): ExternalSendResult {
        val payment = if (isMax) {
            val fee = coreMaxFee?.takeIf { it.isPositive && amount.duffs - it.duffs >= CORE_PAYMENT_DUST_LIMIT_DUFFS }
                ?: return notSent(pair, NotSentReason.GENERIC, "no confirmed fee for the Max")
            val maxNow = try {
                this.source.observeCoreMaxSendableDuffs().first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("external send {}: max sendable unreadable before the send; not sent ({})", pair, safeErrorSummary(e))
                return ExternalSendResult.NotSent(NotSentReason.GENERIC)
            }
            if (maxNow != amount.duffs) {
                return notSent(pair, NotSentReason.BALANCE_CHANGED, "the balance changed since the Max was confirmed")
            }
            val protected = readOrNull("app-locked outputs") { this.source.coreMaxWouldSpendProtectedOutputs() }
                ?: return notSent(pair, NotSentReason.GENERIC, "app-locked output check unreadable")
            if (protected) {
                return notSent(pair, NotSentReason.GENERIC, "the wallet holds app-locked outputs a Max would spend")
            }
            amount - fee
        } else {
            amount
        }
        // Not under [submitUnderWipeBarrier]: the Core send funnel takes the wipe barrier itself
        // around its broadcast (SendCoinsTaskRunner), and [coreSession] pins it to this wallet.
        if (!stillBound(pair, walletIdHex)) return ExternalSendResult.NotSent(NotSentReason.GENERIC)
        return try {
            val txId = this.source.sendCore(destination.address, payment, session = coreSession)
            log.info("external send {}: sent", pair)
            ExternalSendResult.Sent(txId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            classifyCoreSendThrowable(e).also { log.warn("external send {}: {} ({})", pair, it, safeErrorSummary(e)) }
        }
    }

    /**
     * The recipient receives the confirmed [amount]: the lock is `amount + pool fee`
     * ([shieldPoolFeeDuffs]), the fee Rust carves out of the lock. A Max already left the L1
     * fee reserve out of [amount] ([coreToShieldedMaxDuffs]), so there is no Max retry.
     */
    private suspend fun sendCoreToShielded(
        pair: String,
        walletIdHex: String,
        destination: SendDestination.Shielded,
        amount: Dash
    ): ExternalSendResult {
        val feeCredits = readOrNull("shield pool fee") { this.source.shieldedFeeCredits(ShieldedFeeKind.TRANSFER) }
            ?: return notSent(pair, NotSentReason.GENERIC, "shield pool fee unknown")
        val lock = try {
            Dash(Math.addExact(amount.duffs, shieldPoolFeeDuffs(feeCredits)))
        } catch (e: ArithmeticException) {
            return notSent(pair, NotSentReason.GENERIC, "amount out of range")
        }
        return when (val result = shieldFromCoreChecked(pair, walletIdHex, destination.address, lock)) {
            is SdkWriteResult.Broadcast -> when (result.value.outcome) {
                ShieldFromWalletOutcome.COMPLETED ->
                    ExternalSendResult.Sent(displayTxIdOrNull(result.value.lockTxIdOrNull))
                ShieldFromWalletOutcome.SHIELD_PENDING_RETRY -> {
                    log.warn("external send {}: lock out, shield not submitted — the pending-shield sweep completes it", pair)
                    ExternalSendResult.InterruptedCompletesAutomatically
                }
            }
            else -> mapWrite(pair, result)
        }
    }

    private suspend fun shieldFromCoreChecked(
        pair: String,
        walletIdHex: String,
        address: String,
        amount: Dash
    ): SdkWriteResult<ShieldToAddressOutcome> =
        // The shield's own submission hold nests in this one and marks its submission point.
        submitUnderWipeBarrier(pair, walletIdHex) { this.source.shieldFromCore(walletIdHex, address, amount) }

    private suspend fun sendFromShielded(
        pair: String,
        walletIdHex: String,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean
    ): ExternalSendResult {
        val identityId = (destination as? SendDestination.Identity)?.let { decodeIdentityId(it.identityIdBase58) }
        suspend fun attempt(value: Dash): SdkWriteResult<Unit> = submitUnderWipeBarrier(pair, walletIdHex) { mark ->
            mark.submitting()
            when (destination) {
                is SendDestination.Core -> this.source.shieldedWithdrawToCore(walletIdHex, destination.address, value)
                is SendDestination.Shielded -> this.source.shieldedTransfer(walletIdHex, destination.address, value)
                is SendDestination.Platform -> this.source.shieldedUnshield(walletIdHex, destination.address, value)
                is SendDestination.Identity -> this.source.shieldedTopUpIdentity(
                    walletIdHex,
                    checkNotNull(identityId) { "identity destination validated above" },
                    value
                )
            }
        }
        // To Core the asset unlock's Core fee comes out of the withdrawn amount: withdraw it on
        // top so the recipient receives exactly the confirmed amount, a Max included (its
        // [maxSendable] is already what the recipient receives: the READY balance less the pool
        // fee and the Core fee).
        val toCore = destination is SendDestination.Core
        val value = if (toCore) {
            try {
                Dash(Math.addExact(amount.duffs, withdrawalCoreFeeDuffs()))
            } catch (e: ArithmeticException) {
                return notSent(pair, NotSentReason.GENERIC, "amount out of range")
            }
        } else {
            amount
        }
        var result = attempt(value)
        val first = result
        if (isMax && first is SdkWriteResult.NotBroadcast) {
            val adjustment = shieldedMaxFeeAdjustment(value, first)
            if (adjustment != null) {
                // The retry shrinks the withdrawal by the pool-fee deficit: never below DPP's
                // minimum withdrawal (the gross, Core fee included), which DPP would refuse only
                // after the proof. The first attempt's NotBroadcast stands instead.
                if (toCore && adjustment.adjustedAmount.duffs * CREDITS_PER_DUFF < platformMinWithdrawalCredits()) {
                    log.info("external send {}: max retry would fall below the withdrawal minimum; not retried", pair)
                    return mapWrite(pair, first)
                }
                log.info("external send {}: max spend short by the pool fee; retrying once", pair)
                result = attempt(adjustment.adjustedAmount)
            }
        }
        return mapWrite(pair, result)
    }

    private suspend fun sendFromPlatform(
        pair: String,
        walletIdHex: String,
        destination: SendDestination,
        amount: Dash,
        amountCredits: Long,
        destinationIsManagedIdentity: Boolean?
    ): ExternalSendResult {
        return when (destination) {
            is SendDestination.Core -> sendPlatformToCore(pair, walletIdHex, destination, amountCredits)
            is SendDestination.Shielded -> shieldedWrite(pair, walletIdHex) {
                this.source.platformShieldTo(walletIdHex, destination.address, amount)
            }
            is SendDestination.Platform -> {
                val to = decodePlatformAddress(destination.address, network)
                    ?: return notSent(pair, NotSentReason.GENERIC, "invalid platform address")
                nativeWrite(pair, walletIdHex) { this.source.platformTransfer(walletIdHex, to, amountCredits) }
            }
            is SendDestination.Identity -> {
                val identityId = decodeIdentityId(destination.identityIdBase58)
                    ?: return notSent(pair, NotSentReason.GENERIC, "invalid identity id")
                val candidates = readOrNull("platform address balances") {
                    this.source.platformAddressBalances(walletIdHex)
                } ?: return notSent(pair, NotSentReason.GENERIC, "platform address balances unreadable")
                if (amountCredits < PLATFORM_MIN_IDENTITY_FUNDING_CREDITS) {
                    return notSent(pair, NotSentReason.GENERIC, "below the identity funding minimum")
                }
                val minInput = readOrNull("platform minimum input") { this.source.platformMinInputCredits(walletIdHex) }
                    ?.takeIf { it > 0 }
                    ?: return notSent(pair, NotSentReason.GENERIC, "platform minimum input unknown")
                // The first-sorting input pays the fee from what it keeps (DeductFromInput(0)).
                val inputs = selectPlatformWithdrawalInputs(candidates, amountCredits, PLATFORM_TOP_UP_FEE_RESERVE_CREDITS, minInput)
                    ?: return notSent(pair, NotSentReason.INSUFFICIENT_FUNDS, "platform addresses cannot cover the amount and fee")
                val managed = destinationIsManagedIdentity
                    ?: return notSent(pair, NotSentReason.GENERIC, "managed identities unreadable")
                // A NotFound from the external top-up (Platform has no such identity) is raised
                // before signing: classifyBroadcastFailure reads it as NotBroadcast.
                nativeWrite(pair, walletIdHex) {
                    if (managed) {
                        this.source.platformTopUpIdentity(walletIdHex, identityId, inputs)
                    } else {
                        this.source.platformTopUpExternalIdentity(walletIdHex, identityId, inputs)
                    }
                }
            }
        }
    }

    /**
     * Partial withdrawal: the inputs take exactly the gross withdrawal ([selectPlatformWithdrawalInputs]
     * over the cached address balances), the fee payer keeping the SDK preflight's estimated
     * transition fee. The Core fee of the asset unlock comes out of the withdrawn amount, so the
     * gross withdrawal is [amountCredits] + [withdrawalCoreFeeCredits]
     * ([coreWithdrawalCreditsOrNull], as for Identity → Core) and the recipient receives exactly
     * [amountCredits]. Every refusal here happens before anything is signed (NotSent); the SDK
     * re-checks each input against its on-chain balance before signing.
     */
    private suspend fun sendPlatformToCore(
        pair: String,
        walletIdHex: String,
        destination: SendDestination.Core,
        amountCredits: Long
    ): ExternalSendResult {
        val grossCredits = coreWithdrawalCreditsOrNull(amountCredits)
            ?: return notSent(pair, NotSentReason.GENERIC, "outside the platform withdrawal bounds")
        val candidates = readOrNull("platform address balances") { this.source.platformAddressBalances(walletIdHex) }
            ?: return notSent(pair, NotSentReason.GENERIC, "platform address balances unreadable")
        val minInput = readOrNull("platform minimum input") { this.source.platformMinInputCredits(walletIdHex) }
            ?.takeIf { it > 0 }
            ?: return notSent(pair, NotSentReason.GENERIC, "platform minimum input unknown")
        val preflight = readOrNull("withdrawal preflight") { this.source.platformWithdrawalPreflight(walletIdHex) }
            ?: return notSent(pair, NotSentReason.GENERIC, "withdrawal preflight unreadable")
        if (!preflight.canWithdraw) {
            return notSent(pair, NotSentReason.INSUFFICIENT_FUNDS, "the platform addresses cannot fund a withdrawal")
        }
        // A zero estimate would let the fee payer be drained: unknown, not free.
        val feeReserve = preflight.estimatedFeeCredits.takeIf { it > 0 }
            ?: return notSent(pair, NotSentReason.GENERIC, "withdrawal fee estimate unknown")
        val inputs = selectPlatformWithdrawalInputs(candidates, grossCredits, feeReserve, minInput)
            ?: return notSent(pair, NotSentReason.INSUFFICIENT_FUNDS, "platform addresses cannot cover the amount and fee")
        return nativeWrite(pair, walletIdHex) { this.source.platformWithdraw(walletIdHex, destination.address, inputs) }
    }

    private suspend fun sendFromIdentity(
        pair: String,
        walletIdHex: String,
        fromId: ByteArray,
        destination: SendDestination,
        amount: Dash,
        amountCredits: Long
    ): ExternalSendResult {
        return when (destination) {
            is SendDestination.Core -> {
                // The Core fee comes out of the withdrawn amount: withdraw it on top, so the
                // recipient receives exactly the confirmed amount (as Platform → Core).
                val grossCredits = coreWithdrawalCreditsOrNull(amountCredits)
                    ?: return notSent(pair, NotSentReason.GENERIC, "outside the withdrawal bounds")
                nativeWrite(pair, walletIdHex) {
                    this.source.identityWithdraw(walletIdHex, fromId, grossCredits, destination.address)
                }
            }
            is SendDestination.Platform -> {
                val to = decodePlatformAddress(destination.address, network)
                    ?: return notSent(pair, NotSentReason.GENERIC, "invalid platform address")
                nativeWrite(pair, walletIdHex) {
                    this.source.identityTransferToAddress(walletIdHex, fromId, to, amountCredits)
                }
            }
            is SendDestination.Identity -> {
                val toId = decodeIdentityId(destination.identityIdBase58)
                    ?: return notSent(pair, NotSentReason.GENERIC, "invalid identity id")
                nativeWrite(pair, walletIdHex) { this.source.identityTransfer(walletIdHex, fromId, toId, amountCredits) }
            }
            is SendDestination.Shielded -> shieldedWrite(pair, walletIdHex) {
                this.source.identityShieldTo(walletIdHex, fromId, destination.address, amount)
            }
        }
    }

    /**
     * One [ShieldedBalanceService] write (it pins [walletIdHex] itself and classifies its own
     * outcome), under the wipe barrier after the bound-wallet re-check; mapped by [mapWrite].
     */
    private suspend fun shieldedWrite(
        pair: String,
        walletIdHex: String,
        call: suspend () -> SdkWriteResult<Unit>
    ): ExternalSendResult {
        val result = submitUnderWipeBarrier(pair, walletIdHex) { mark ->
            mark.submitting()
            call()
        }
        if (result is SdkWriteResult.Broadcast) log.info("external send {}: sent", pair)
        return mapWrite(pair, result)
    }

    /**
     * One raw SDK credits call, under the wipe barrier after the wallet re-check, classified by
     * [classifyBroadcastFailure].
     */
    private suspend fun nativeWrite(pair: String, walletIdHex: String, call: suspend () -> Unit): ExternalSendResult {
        val result: SdkWriteResult<Unit> = submitUnderWipeBarrier(pair, walletIdHex) { mark ->
            try {
                mark.submitting()
                call()
                SdkWriteResult.Broadcast(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                classifyBroadcastFailure(e)
            } catch (e: LinkageError) {
                // A native-boundary failure before the call ran (e.g. UnsatisfiedLinkError).
                SdkWriteResult.NotBroadcast("native library unavailable", e)
            }
        }
        if (result is SdkWriteResult.Broadcast) log.info("external send {}: sent", pair)
        return mapWrite(pair, result)
    }

    /**
     * [write] under the wallet-wipe barrier: a shared [FundingSelectionLock] submission hold,
     * as every SDK broadcast takes ([FundingSelectionLock.withSharedSubmission]), with the final
     * bound-wallet check ([stillBound]) INSIDE it, so a Reset Wallet either refuses the write
     * before the check or waits for it to return. [write] calls [SubmissionMark.submitting]
     * right before the call that may put something on the network (a nested submission hold
     * marks it itself).
     * - Refused (a wipe was under way): nothing ran, NotBroadcast (Not sent).
     * - Cancelled by a wipe: NotBroadcast before the mark, Ambiguous after it
     *   ([wipeCancelledWriteResult]), never a cancellation that reads as "nothing happened".
     * - Not the bound wallet: NotBroadcast, nothing called.
     * Shared holds are reentrant, so a write whose own path holds the lock again nests in this one.
     */
    private suspend fun <T> submitUnderWipeBarrier(
        pair: String,
        walletIdHex: String,
        write: suspend (SubmissionMark) -> SdkWriteResult<T>
    ): SdkWriteResult<T> = fundingSelection.withSharedSubmission<SdkWriteResult<T>>(
        refused = { e -> SdkWriteResult.NotBroadcast("a wallet wipe is under way", e) },
        cancelled = { e, submitted -> wipeCancelledWriteResult("external send $pair", null, e, submitted) }
    ) { mark ->
        if (!stillBound(pair, walletIdHex)) {
            SdkWriteResult.NotBroadcast("the bound wallet changed")
        } else {
            write(mark)
        }
    }

    /**
     * [hex] when it is a 64-char hex txid (the display-order form `AssetLockEntity` and the
     * transaction result screen key on), else null: a missing or malformed txid is only a
     * missing detail of a [ExternalSendResult.Sent], never a failure.
     */
    private fun displayTxIdOrNull(hex: String?): String? =
        hex?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
            ?.lowercase()

    private fun mapWrite(pair: String, result: SdkWriteResult<*>): ExternalSendResult = when (result) {
        is SdkWriteResult.Broadcast -> ExternalSendResult.Sent(null)
        is SdkWriteResult.NotBroadcast -> {
            val reason = notSentReasonFor(result)
            log.warn("external send {}: not sent ({}; {})", pair, reason, safeErrorSummary(result.cause))
            ExternalSendResult.NotSent(reason)
        }
        is SdkWriteResult.Ambiguous -> {
            log.error("external send {}: outcome unconfirmed — may have gone through; do NOT retry ({})", pair, safeErrorSummary(result.cause))
            ExternalSendResult.MayHaveGoneThrough
        }
    }

    /** Re-read the bound SDK wallet right before a write: it must still be [walletIdHex]. */
    private suspend fun stillBound(pair: String, walletIdHex: String): Boolean {
        val now = readOrNull("bound wallet") { this.source.boundWalletIdOrNull() }
        val same = now != null && now.equals(walletIdHex, ignoreCase = true)
        if (!same) log.warn("external send {}: the bound SDK wallet changed before submission; not sent", pair)
        return same
    }

    private fun destinationValid(destination: SendDestination): Boolean = when (val parsed =
        detectSendDestination(destination.display, network)
    ) {
        is DestinationParse.Valid -> parsed.destination::class == destination::class
        else -> false
    }

    private suspend fun <T : Any> readOrNull(what: String, read: suspend () -> T?): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("external send: {} unreadable ({})", what, safeErrorSummary(e))
        null
    }

    private fun notSent(pair: String, reason: NotSentReason, why: String): ExternalSendResult.NotSent {
        log.info("external send {}: not sent ({}: {})", pair, reason, why)
        return ExternalSendResult.NotSent(reason)
    }

    companion object {
        private val log = LoggerFactory.getLogger(ExternalSendServiceImpl::class.java)

        /** How often the Platform / identity balances (no live feed) are re-read while observed. */
        internal const val BALANCE_POLL_MS = 15_000L

        /** Unattended Core → Platform resume attempts per funding, per process. */
        internal const val MAX_PLATFORM_RESUME_ATTEMPTS_PER_PROCESS = 3

        private fun kindOf(destination: SendDestination): String = when (destination) {
            is SendDestination.Core -> "Core"
            is SendDestination.Shielded -> "Shielded"
            is SendDestination.Platform -> "Platform"
            is SendDestination.Identity -> "Identity"
        }

        private fun shieldedKindFor(destinationKind: SendBalance): ShieldedFeeKind = when (destinationKind) {
            SendBalance.CORE -> ShieldedFeeKind.WITHDRAWAL
            SendBalance.SHIELDED -> ShieldedFeeKind.TRANSFER
            SendBalance.PLATFORM -> ShieldedFeeKind.UNSHIELD
            SendBalance.IDENTITY -> ShieldedFeeKind.IDENTITY_TOP_UP
        }
    }
}
