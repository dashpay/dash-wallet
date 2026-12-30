/*
 * Copyright 2023 Dash Core Group.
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

package de.schildbach.wallet.payments

import de.schildbach.wallet.Constants
import de.schildbach.wallet.service.platform.sdk.BridgedTxResult
import de.schildbach.wallet.service.platform.sdk.ReservationLockMirror
import de.schildbach.wallet.service.platform.sdk.SdkBridgedTransactionFactory
import de.schildbach.wallet.service.platform.sdk.SdkL1SendService
import de.schildbach.wallet.service.platform.sdk.SdkWriteResult
import de.schildbach.wallet.service.platform.sdk.toSdkNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.dash.wallet.common.data.ResponseResource
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.InsufficientFundsException
import org.dash.wallet.common.services.PaymentSubmissionPendingException
import org.dash.wallet.common.services.WalletSession
import org.dash.wallet.integrations.maya.api.MayaBlockchainApi
import org.dash.wallet.integrations.maya.api.MayaException
import org.dash.wallet.integrations.maya.api.MayaWebApi
import org.dash.wallet.integrations.maya.api.swapErrorForLog
import org.dash.wallet.integrations.maya.model.SwapQuoteRequest
import org.dash.wallet.integrations.maya.model.SwapTradeUIModel
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.keywallet.DecodedTransaction
import org.dashfoundation.dashsdk.keywallet.TransactionDecoder
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.math.RoundingMode
import javax.inject.Inject

/**
 * The exact scriptPubKey a MAYACHAIN memo output must carry: `OP_RETURN`
 * (0x6a) followed by the minimal push of [memo] — a direct-length push up
 * to 75 bytes, `OP_PUSHDATA1` (0x4c) beyond (the 80-byte relay ceiling
 * keeps anything larger out). Pure, so the verifier can compare the SDK's
 * output byte-for-byte instead of pattern-matching.
 */
internal fun expectedOpReturnScript(memo: ByteArray): ByteArray {
    require(memo.isNotEmpty()) { "memo must not be empty" }
    require(memo.size <= SdkL1SendService.MAX_MAYA_MEMO_BYTES) { "memo exceeds the OP_RETURN limit" }
    return if (memo.size <= 75) {
        byteArrayOf(0x6a, memo.size.toByte()) + memo
    } else {
        byteArrayOf(0x6a, 0x4c, memo.size.toByte()) + memo
    }
}

/**
 * Pre-broadcast verification of the MAYACHAIN UTXO deposit shape
 * (https://docs.mayaprotocol.com/mayachain-dev-docs/concepts/sending-transactions,
 * "UTXO Chains") against the SDK-decoded signed transaction:
 *
 * - `VOUT0` pays [vaultAddressBase58] exactly [vaultDuffs];
 * - `VOUT1` is a zero-value output whose script is byte-for-byte the
 *   OP_RETURN push of [memo] ([expectedOpReturnScript]);
 * - at most one further output, and when present it is P2PKH change paying
 *   the FIRST input's own address (MAYAChain identifies the depositor by
 *   VIN0 and sends refunds there — change anywhere else strands a refund).
 *
 * Returns null when the shape holds, otherwise a human-readable reason.
 * Nothing has been broadcast when this runs, so a non-null result is always
 * recoverable: release the reservation and surface the error. Pure over the
 * decoded transaction — host-testable without a wallet or native library.
 */
internal fun verifyMayaDepositShape(
    tx: DecodedTransaction,
    vaultAddressBase58: String,
    vaultDuffs: Long,
    memo: ByteArray
): String? {
    if (tx.inputs.isEmpty()) {
        return "transaction has no inputs"
    }
    if (tx.outputs.size !in 2..3) {
        return "expected 2 or 3 outputs (vault, memo[, change]), found ${tx.outputs.size}"
    }

    val vaultOutput = tx.outputs[0]
    if (vaultOutput.address == null) {
        return "VOUT0 is not a plain address output"
    }
    if (vaultOutput.address != vaultAddressBase58) {
        return "VOUT0 pays ${vaultOutput.address}, expected the Asgard vault $vaultAddressBase58"
    }
    if (vaultOutput.valueDuffs != vaultDuffs) {
        return "VOUT0 carries ${vaultOutput.valueDuffs} duffs, expected $vaultDuffs"
    }

    val memoOutput = tx.outputs[1]
    if (memoOutput.valueDuffs != 0L) {
        return "VOUT1 OP_RETURN must be zero-value, carries ${memoOutput.valueDuffs} duffs"
    }
    if (!memoOutput.scriptPubkey.contentEquals(expectedOpReturnScript(memo))) {
        return "VOUT1 is not the OP_RETURN of the swap memo"
    }

    if (tx.outputs.size == 3) {
        val change = tx.outputs[2]
        // P2PKH shape: OP_DUP OP_HASH160 <20-byte hash> OP_EQUALVERIFY OP_CHECKSIG.
        val script = change.scriptPubkey
        val isP2pkh = script.size == 25 &&
            script[0] == 0x76.toByte() && script[1] == 0xa9.toByte() && script[2] == 0x14.toByte() &&
            script[23] == 0x88.toByte() && script[24] == 0xac.toByte()
        if (!isP2pkh || change.address == null) {
            return "VOUT2 change is not P2PKH"
        }
        // change-to-VIN0: the decoder recovers VIN0's address from a
        // P2PKH-shaped scriptSig (`<sig> <pubkey>`). Only checkable when
        // that recovery succeeded; otherwise the engine's own
        // change_to_first_input contract is the guarantee.
        val vin0Address = tx.inputs[0].address
        if (vin0Address != null && change.address != vin0Address) {
            return "VOUT2 change does not pay VIN0's address"
        }
    }
    return null
}


/**
 * Wallet-module implementation of the Maya integration's [MayaBlockchainApi]:
 * builds the swap deposit on the Kotlin SDK's deferred build/broadcast
 * surface ([SdkL1SendService.buildDeferredMayaDeposit] — vault VOUT0,
 * OP_RETURN memo VOUT1, change back to VIN0's address VOUT2, no BIP-69
 * reordering), verifies the shape from the signed bytes BEFORE anything
 * reaches the network ([verifyMayaDepositShape], over the SDK's own
 * [TransactionDecoder]), then broadcasts. Lives here so integrations/maya
 * stays free of wallet-engine types.
 *
 * DASHJ-FREE: building, signing, decoding, verifying and broadcasting all
 * run on the SDK. The only dashj left on this flow is inside the
 * transition-only [ReservationLockMirror] (which dies with Phase 2) and
 * the shared display bridge.
 *
 * Failure semantics (funds-critical):
 * - build/verify failure → reservation released, recoverable error, no
 *   funds moved;
 * - broadcast refused provably pre-network → released, recoverable error;
 * - broadcast outcome AMBIGUOUS → the reservation is KEPT (releasing would
 *   let a rebuilt retry select different inputs and pay the vault twice if
 *   the first deposit did reach the network — the BIP70 field-test lesson)
 *   and the error tells the user not to retry.
 *
 * MAX sells never under-deliver: the quote is [maxSwapDepositAmount], which is
 * `spendable − fee reserve`, and the deposit then pays exactly that as an
 * ordinary fixed-amount send — quote and payment are equal by construction, so
 * there is no gap for NEAR Intents to refuse. The reserve's unused remainder
 * returns as change, which also keeps a wallet-owned output in the transaction
 * so it confirms and settles normally (a changeless drain did not — see
 * `mayaMaxFeeReserveDuffs`). A balance drop between quote and build is caught
 * by the pre-build re-measurement.
 */
class MayaBlockchainApiImpl @Inject constructor(
    private val sdkL1SendService: SdkL1SendService,
    private val mayaWebApi: MayaWebApi,
    private val reservationLockMirror: ReservationLockMirror,
    private val bridgedTransactionFactory: SdkBridgedTransactionFactory,
    // Resolves and re-checks the wallet a swap was confirmed on. A Provider, so this API never
    // pins the payment service's own dependency graph.
    private val walletPayments: javax.inject.Provider<WalletSendPaymentService>,
    /**
     * The process-wide wipe barrier: the deposit's broadcast, its last ownership check and its
     * bridge run in one shared hold of it, so a Reset Wallet never has the bridge mutate a wallet
     * that is being detached.
     */
    private val fundingSelection: FundingSelectionLock
) : MayaBlockchainApi {
    companion object {
        private val log: Logger = LoggerFactory.getLogger(MayaBlockchainApiImpl::class.java)

        /** Duffs per DASH as a decimal shift (1 DASH = 1e8 duffs). */
        private const val DUFFS_DECIMAL_SHIFT = 8
    }

    override suspend fun maxSwapDepositAmount(): Dash =
        Dash(sdkL1SendService.maxMayaDepositDuffs())

    override suspend fun commitSwapTransaction(
        tradeId: String,
        swapTradeUIModel: SwapTradeUIModel,
        session: WalletSession?,
        onDepositing: suspend () -> Unit
    ): ResponseResource<SwapTradeUIModel> {
        // The wallet the swap was confirmed on, before the measurement and the quote below wait.
        val confirmedOn = session ?: walletPayments.get().currentWalletSession()
        log.info(
            "commitSwapTransaction {}: {} -> {}",
            tradeId,
            swapTradeUIModel.inputCurrency,
            swapTradeUIModel.outputAsset
        )
        // A MAX sell arrives quoted at the FULL spendable balance (the UI fills
        // the amount from the balance so `maximum` can be detected by equality).
        // The mining fee has to come from somewhere, so re-quote at the measured
        // maximum deposit before asking Maya for a price — quoting the full
        // balance would price a deposit that cannot be built, and paying the
        // vault less than the quote is exactly the under-delivery we refuse.
        val quoteAmount = if (swapTradeUIModel.maximum) {
            // Contained: the measurement refuses (throws) when the wallet holds
            // app-locked outputs a max deposit would sweep, and can fail on
            // gate/bind errors — surface those as a recoverable failure rather
            // than letting them escape into the caller's scope.
            val maxDeposit = try {
                maxSwapDepositAmount()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log.error("maya max sell: deposit fee measurement failed", t)
                return ResponseResource.Failure(
                    (t as? Exception) ?: MayaException(t.message ?: "could not size the swap deposit"),
                    false,
                    0,
                    t.message
                )
            }
            if (maxDeposit.duffs <= 0L) {
                return ResponseResource.Failure(
                    MayaException("balance too low to cover a swap deposit and its fee"),
                    false,
                    0,
                    null
                )
            }
            log.info(
                "maya max sell: re-quoting at the measured max deposit {} (was {})",
                maxDeposit.toFriendlyString(),
                swapTradeUIModel.amount.dash
            )
            swapTradeUIModel.amount.copy().apply { dash = maxDeposit.toBigDecimal() }
        } else {
            swapTradeUIModel.amount
        }
        val resultSwapTrade = mayaWebApi.getSwapInfo(
            SwapQuoteRequest(
                amount = quoteAmount,
                source_maya_asset = "DASH.DASH",
                target_maya_asset = swapTradeUIModel.outputAsset,
                fiatCurrency = swapTradeUIModel.amount.fiatCode,
                targetAddress = swapTradeUIModel.destinationAddress,
                maximum = swapTradeUIModel.maximum
            )
        )
        return if (resultSwapTrade is ResponseResource.Success) {
            onDepositing()
            buildAndSendSwapTx(resultSwapTrade.value, confirmedOn)
        } else {
            resultSwapTrade
        }
    }

    override suspend fun buildAndSendSwapTx(
        swapTradeUIModel: SwapTradeUIModel,
        session: WalletSession?
    ): ResponseResource<SwapTradeUIModel> {
        // The wallet the swap was confirmed on (review 5560810479). The SDK builds from whichever
        // wallet is bound, so the build is bracketed: refused before it when that wallet is gone,
        // and after it - its reservation released - when it went during the build. A wipe retires
        // the old wallet before it unbinds anything, so a wallet still owned on both sides of the
        // build was the bound one throughout.
        val confirmedOn = session ?: walletPayments.get().currentWalletSession()
        try {
            val origin = walletPayments.get().walletOf(confirmedOn)
            // memo documentation:
            //   https://docs.mayaprotocol.com/mayachain-dev-docs/concepts/transaction-memos#swap
            // SWAP:ASSET:DESTADDR[:AFFILIATE:FEE]
            val memo = swapTradeUIModel.memo
                ?: "=:${swapTradeUIModel.outputAsset}:${swapTradeUIModel.destinationAddress}"
            val memoBytes = memo.toByteArray()
            // Guard the OP_RETURN size up front (the SDK build re-checks
            // pre-reservation): long token identifiers (an asset contract
            // address plus the destination address) are what push a memo
            // past the limit — fail with a real error the UI can surface.
            if (memoBytes.size > SdkL1SendService.MAX_MAYA_MEMO_BYTES) {
                log.error(
                    "maya swap memo too long: {} bytes (max {}): {}",
                    memoBytes.size, SdkL1SendService.MAX_MAYA_MEMO_BYTES, memo
                )
                return ResponseResource.Failure(
                    MayaException(
                        "swap memo too long for OP_RETURN: ${memoBytes.size} > " +
                            "${SdkL1SendService.MAX_MAYA_MEMO_BYTES} bytes"
                    ),
                    false,
                    0,
                    null
                )
            }
            log.info("memo: {}", memo)

            // Vault amount per https://docs.mayaprotocol.com/mayachain-dev-docs/concepts/sending-transactions:
            // the swap fee rides on top of the sell amount for a normal
            // sell; a MAX sell was quoted against the whole spendable
            // balance, so the fee comes out of the quoted amount itself.
            // BigDecimal DASH → duffs by decimal shift; longValueExact is
            // safe because the scale is pinned to 8 first.
            val quotedDuffs = if (!swapTradeUIModel.maximum) {
                swapTradeUIModel.amount.dash + swapTradeUIModel.feeAmount.dash
            } else {
                swapTradeUIModel.amount.dash
            }.setScale(DUFFS_DECIMAL_SHIFT, RoundingMode.HALF_UP)
                .movePointRight(DUFFS_DECIMAL_SHIFT)
                .longValueExact()

            val vaultDuffs = quotedDuffs

            // A MAX sell was quoted at the drain-measured maximum deposit.
            // Re-measure with the REAL memo before
            // building: if the spendable balance dropped since the quote, the
            // deposit can no longer pay the quoted amount, and paying the vault
            // LESS than quoted is never acceptable — NEAR Intents refuses
            // under-delivery (~1h wait, then a refund minus 0.001 DASH) and Maya
            // would execute a swap for an amount the user never agreed to. Abort
            // with a recoverable error and let the user re-quote instead.
            //
            // This can only fire on a real balance drop: the quote reserved for a
            // worst-case 80-byte memo, so re-measuring with the actual (shorter
            // or equal) memo can only raise the ceiling, never lower it.
            if (swapTradeUIModel.maximum) {
                val maxDeposit = sdkL1SendService.maxMayaDepositDuffs(memoBytes.size)
                if (vaultDuffs > maxDeposit) {
                    log.warn(
                        "maya max sell aborted: quoted {} duffs exceeds the {} duffs now depositable",
                        vaultDuffs, maxDeposit
                    )
                    return ResponseResource.Failure(
                        MayaException(
                            "wallet balance changed; the deposit would fall below the quoted " +
                                "amount — please request a new quote"
                        ),
                        false,
                        0,
                        null
                    )
                }
            }

            // Build + sign with the funding inputs RESERVED, no broadcast.
            // A MAX sell is an ORDINARY fixed-amount send of
            // `spendable − reserve` (maxMayaDepositDuffs), not a drain — so it
            // names its amount like any other deposit and leaves change. The
            // flag only marks sweep scale, for the app-locked-output guard.
            val payment = sdkL1SendService.buildDeferredMayaDeposit(
                swapTradeUIModel.vaultAddress,
                vaultDuffs,
                memoBytes,
                isMaxDeposit = swapTradeUIModel.maximum,
                // asked again under the SDK's funding hold, right before it selects
                stillOwned = { refusedForItsWallet(confirmedOn) == null }
            )
            refusedForItsWallet(confirmedOn)?.let { refusal ->
                // The build may have selected the replacement wallet's funds. Nothing was sent.
                sdkL1SendService.releaseDeferredPayment(payment)
                return refusal
            }

            // Assert the deposit shape from the signed bytes BEFORE any
            // broadcast decision — a mis-shaped deposit to a Maya vault
            // strands funds. Decoded with the SDK's own consensus decoder;
            // a decode failure counts as a failed shape check (released,
            // recoverable), never as a broadcastable pass.
            // The app chose the amount for every deposit now, max included, so
            // the quote IS the expectation and the shape check stays an exact
            // comparison against it.
            val depositDuffs = vaultDuffs
            val shapeError = try {
                verifyMayaDepositShape(
                    TransactionDecoder.decode(payment.rawTxBytes, toSdkNetwork(Constants.NETWORK_PARAMETERS)),
                    swapTradeUIModel.vaultAddress,
                    depositDuffs,
                    memoBytes
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                "signed bytes failed to decode: ${t.message}"
            }
            if (shapeError != null) {
                log.error("maya swap deposit {} has the wrong shape: {}", payment.txidHex, swapErrorForLog(shapeError))
                sdkL1SendService.releaseDeferredPayment(payment)
                return ResponseResource.Failure(
                    MayaException("swap deposit failed pre-broadcast verification: $shapeError"),
                    false,
                    0,
                    null
                )
            }

            // Reservation mirror — TRANSITION-ONLY, same rationale and
            // lifetime as the BIP70 mirror: dashj-side spenders (manual
            // sends, the background CoinJoin mixer) have their own coin
            // selection and no view of the SDK reservation. Best-effort; a
            // lock failure must not fail the swap.
            runCatching { reservationLockMirror.setLocks(payment, locked = true) }
                .onFailure { log.warn("failed to mirror the maya reservation into wallet locks", it) }

            refusedForItsWallet(confirmedOn)?.let { refusal ->
                runCatching { reservationLockMirror.setLocks(payment, locked = false) }
                    .onFailure { log.warn("failed to clear the mirrored maya reservation locks", it) }
                sdkL1SendService.releaseDeferredPayment(payment)
                return refusal
            }
            log.info("maya swap deposit {}: broadcasting", payment.txidHex)
            // The broadcast, the last ownership check and the bridge in ONE hold of the wipe
            // barrier; the SDK service's own hold nests inside it. A wipe that refuses or cancels
            // it before the broadcast leaves nothing sent (the reservation and its mirrored locks
            // go with the wiped wallet). One that cancels it once the broadcast was made leaves
            // the deposit maybe-sent: nothing more runs, no bridge into a wallet being wiped.
            return fundingSelection.withSharedSubmission(
                refused = { e -> wipedBeforeBroadcast(payment.txidHex, e) },
                cancelled = { e, submitted ->
                    if (submitted) wipedAfterBroadcast(payment.txidHex, e) else wipedBeforeBroadcast(payment.txidHex, e)
                }
            ) { mark -> broadcastDepositUnderHold(mark, payment, swapTradeUIModel, origin, confirmedOn) }
        } catch (e: CancellationException) {
            // Never convert cancellation into Failure: if the coroutine is
            // cancelled after the broadcast, a Failure would tell the caller
            // the swap failed and invite a retry — a double swap. Propagate
            // so the caller's scope handles it as a cancellation.
            throw e
        } catch (t: Throwable) {
            if (isInsufficientFunds(t)) {
                // Neutral exception so the maya module can detect it without
                // wallet-engine types.
                return ResponseResource.Failure(InsufficientFundsException(t.message, t), false, 0, t.message)
            }
            log.error("failed to build/send maya swap deposit", t)
            return ResponseResource.Failure(
                (t as? Exception) ?: MayaException(t.message ?: "maya swap deposit failed"),
                false,
                0,
                t.message
            )
        }
    }

    /** A Reset Wallet refused or cancelled the deposit before its broadcast: nothing was sent. */
    private fun wipedBeforeBroadcast(txIdHex: String, cause: Throwable): ResponseResource.Failure {
        log.warn("maya swap deposit {} not broadcast: the wallet is being wiped", txIdHex, cause)
        return ResponseResource.Failure(
            MayaException("swap deposit was not broadcast: the wallet is being reset; no funds moved"),
            false,
            0,
            null
        )
    }

    /** A Reset Wallet cancelled the deposit once its broadcast was made: it may be on the network. */
    private fun wipedAfterBroadcast(txIdHex: String, cause: WalletWipedCancellationException): ResponseResource.Failure {
        val pending = WalletWipedDuringSubmissionException(txIdHex, cause)
        log.error("maya swap deposit {}: a wallet wipe cancelled it after the broadcast; NOT retryable", txIdHex, cause)
        return ResponseResource.Failure(pending, false, 0, pending.message)
    }

    /** [buildAndSendSwapTx] from the broadcast on, inside its hold of the wipe barrier. */
    private suspend fun broadcastDepositUnderHold(
        mark: SubmissionMark,
        payment: de.schildbach.wallet.service.platform.sdk.SdkDeferredPayment,
        swapTradeUIModel: SwapTradeUIModel,
        origin: org.bitcoinj.wallet.Wallet?,
        confirmedOn: WalletSession?
    ): ResponseResource<SwapTradeUIModel> {
            // Ownership asked again inside the SDK's funding hold (this one, nested).
            return when (
                val result = sdkL1SendService.broadcastDeferredPayment(payment) { refusedForItsWallet(confirmedOn) == null }
            ) {
                is SdkWriteResult.Broadcast -> {
                    mark.submitting()
                    // A wipe raised during the broadcast stops this here, before the bridge:
                    // reported maybe-sent by the enclosing hold.
                    currentCoroutineContext().ensureActive()
                    // Before the cutover the deposit is bridged into the dashj wallet of record,
                    // as every SDK send then is, so the confirmation screen and the tx list see it
                    // at once, and the mirrored reservation locks are deliberately kept: should
                    // the bridge fail, the stale lock keeps dashj's selection off a coin that is
                    // already gone. Non-fatal: the funds ARE sent.
                    //
                    // After the cutover nothing is committed into dashj (the SDK owns L1; the
                    // display rows come from the SDK), so the spent outpoints stay dashj spend
                    // candidates for good, and a lock left on them would make the app-lock guard
                    // refuse every later Max send and Max quote. They are released, as a plain or
                    // BIP70 payment releases its own once broadcast.
                    if (refusedForItsWallet(confirmedOn) != null) {
                        // Sent, but the wallet that sent it is no longer installed: never commit
                        // it anywhere; it is still a sent deposit.
                        log.warn("maya swap deposit {} broadcast; its wallet is gone, not bridging it", result.value)
                    } else if (sdkL1SendService.cutoverCommittedOrUnknown() != false) {
                        runCatching { reservationLockMirror.setLocks(payment, locked = false) }
                            .onFailure { log.warn("failed to clear the mirrored maya reservation locks", it) }
                        // The send analytics the bridge logs before the cutover.
                        bridgedTransactionFactory.logSendInBackground(result.value)
                    } else {
                        when (val bridged = bridgedTransactionFactory.bridge(result.value, originWallet = origin)) {
                            is BridgedTxResult.Bridged -> Unit
                            is BridgedTxResult.NotBridged -> log.warn(
                                "maya swap deposit {} broadcast but the display bridge failed ({})",
                                result.value, bridged.reason
                            )
                        }
                    }
                    swapTradeUIModel.txid = result.value
                    ResponseResource.Success(swapTradeUIModel)
                }
                is SdkWriteResult.NotBroadcast -> {
                    // Provably never reached the network: free the inputs so a
                    // retry can rebuild cleanly.
                    runCatching { reservationLockMirror.setLocks(payment, locked = false) }
                        .onFailure { log.warn("failed to clear the mirrored maya reservation locks", it) }
                    sdkL1SendService.releaseDeferredPayment(payment)
                    ResponseResource.Failure(
                        MayaException("swap deposit was not broadcast (${result.reason}); no funds moved"),
                        false,
                        0,
                        null
                    )
                }
                is SdkWriteResult.Ambiguous -> {
                    mark.submitting()
                    // The deposit MAY be on the network. Keep the reservation
                    // AND the mirrored locks: releasing would let a rebuilt
                    // retry select different inputs and pay the vault twice.
                    log.error(
                        "maya swap deposit {} outcome unconfirmed — inputs stay reserved; NOT retryable",
                        payment.txidHex, result.cause
                    )
                    // A PaymentSubmissionPendingException, so the preview reports "may have
                    // been sent" and withholds a retry instead of showing a conversion error.
                    ResponseResource.Failure(
                        PaymentSubmissionPendingException(
                            payment.txidHex,
                            result.cause,
                            "swap deposit ${payment.txidHex} outcome is unconfirmed; it may already be on the network"
                        ),
                        false,
                        0,
                        null
                    )
                }
            }
    }

    /**
     * A failure to return when the wallet the swap was confirmed on has been wiped or replaced, or
     * null while it is still the installed one.
     */
    private fun refusedForItsWallet(session: WalletSession?): ResponseResource.Failure? = try {
        walletPayments.get().walletOf(session)
        null
    } catch (e: IllegalStateException) {
        log.warn("maya swap refused: {}", e.message)
        ResponseResource.Failure(e, false, 0, e.message)
    }

    /**
     * The engine's pre-broadcast funding shortfall. Only ever consulted for
     * throws from the BUILD step, which never broadcasts.
     *
     * Matched on the TYPE — [DashSdkError.PlatformWallet.CoreInsufficientFunds],
     * FFI code 22 — not on message text. The string form was written when the
     * shortfall reached us only as key-wallet's `Insufficient funds` Display
     * wrapped in a build failure; the SDK types it now, and a matcher keyed on
     * wording silently stops recognising a shortfall the moment that wording
     * changes, turning "not enough funds" into an opaque swap failure. The
     * cause chain is still walked: the typed error can arrive wrapped.
     */
    private fun isInsufficientFunds(t: Throwable): Boolean =
        generateSequence(t) { it.cause?.takeIf { cause -> cause !== it } }
            .take(5)
            .any { it is DashSdkError.PlatformWallet.CoreInsufficientFunds }
}
