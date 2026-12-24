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

package de.schildbach.wallet.ui.shielded

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.payments.ChainLockedCoinSelector
import de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
import de.schildbach.wallet.service.platform.sdk.L1ShadowSyncService
import de.schildbach.wallet.service.platform.sdk.L1VerificationStatus
import de.schildbach.wallet.service.platform.sdk.ShadowSyncPhase
import de.schildbach.wallet.service.platform.sdk.ShadowSyncProgress
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.sendableShieldedBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedSyncStatus
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.dash.wallet.common.money.Fiat
import de.schildbach.wallet.data.WalletData
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.BlockchainState
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.services.BlockchainStateProvider
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.ui.enter_amount.processAmountKeyInput
import org.slf4j.LoggerFactory
import java.util.Locale
import javax.inject.Inject
import de.schildbach.wallet.util.format
import de.schildbach.wallet.util.setAmount
import de.schildbach.wallet.util.setFiatAmount
import de.schildbach.wallet.util.toDashjFiat
import de.schildbach.wallet.util.toDashjCoin
import de.schildbach.wallet.util.toNeutralCoin
import de.schildbach.wallet.util.toNeutralFiat
import de.schildbach.wallet.util.toTxId
import de.schildbach.wallet.util.toSha256Hash

/**
 * The blocked-ToShielded toast's LIVE verification status, derived from
 * the L1 shadow-sync harness ([L1ShadowSyncService.verificationStatus] +
 * [L1ShadowSyncService.progress]) by [mapVerificationStatus]. `null`
 * means "no usable live data" and the toast falls back to the static
 * "Verifying your balance — transfers … available shortly" copy.
 */
sealed class ShieldedVerificationStatus {
    /**
     * The shadow chain is still scanning. Block counts are pre-formatted
     * with digit grouping (host-JVM-testable; the composable only fills
     * the string template).
     */
    data class Scanning(
        val scannedBlocks: String,
        val targetBlocks: String,
        val percent: Int
    ) : ShieldedVerificationStatus()

    /** Chain synced; balance parity not confirmed yet (probe pending / non-terminal mismatch). */
    object AlmostDone : ShieldedVerificationStatus()

    /** The harness stood down (terminal) — tell the tester to export logs. */
    object Failed : ShieldedVerificationStatus()
}

/**
 * Map the harness state to the toast's [ShieldedVerificationStatus] —
 * pure, host-JVM-testable. Scanning picks the single most meaningful
 * block pair: the header counts during the header phase, the
 * wallet-relevant filter-scan counts from then on (falling back to the
 * header pair while the filter block has no target yet); no usable
 * target → `null` (static fallback copy). VERIFIED also maps to `null`:
 * the funding gate opens on the next check and the toast disappears.
 */
internal fun mapVerificationStatus(
    status: L1VerificationStatus,
    progress: ShadowSyncProgress,
    locale: Locale = Locale.getDefault()
): ShieldedVerificationStatus? = when (status) {
    L1VerificationStatus.FAILED -> ShieldedVerificationStatus.Failed
    L1VerificationStatus.PROBING -> ShieldedVerificationStatus.AlmostDone
    L1VerificationStatus.SCANNING -> {
        val useFilters = progress.phase != ShadowSyncPhase.HEADERS && progress.filterTarget > 0
        val (height, target) = if (useFilters) {
            progress.filterHeight to progress.filterTarget
        } else {
            progress.headerHeight to progress.headerTarget
        }
        if (target > 0) {
            ShieldedVerificationStatus.Scanning(
                scannedBlocks = String.format(locale, "%,d", height.coerceIn(0, target)),
                targetBlocks = String.format(locale, "%,d", target),
                percent = progress.overallPercent.toInt().coerceIn(0, 100)
            )
        } else {
            null
        }
    }
    L1VerificationStatus.UNKNOWN, L1VerificationStatus.VERIFIED -> null
}

/**
 * Why the transfer screen's blocked-state toast is showing — the pure,
 * host-JVM-testable priority mapping behind
 * [ShieldedTransferUIState.blockedReason]; the composable only picks the
 * string. Ordered by which problem the user must wait out first:
 *
 * 1. [CHAIN_SYNCING] — the runtime is not up or the L1 chain is still
 *    syncing. Shielded → Dash Wallet is blocked until the chain is synced;
 *    Dash Wallet → Shielded only while its funding gate is closed too (the
 *    wallet's first scan, or no engine), not during an ordinary catch-up
 *    ([ShieldedTransferUIState.chainBlocksDirection]).
 * 2. [POOL_SYNCING] — the shielded pool is still catching up
 *    ([ShieldedSyncStatus] != READY); both directions are blocked (see
 *    [ShieldedTransferUIState.shieldedPoolReady]).
 * 3. [FUNDING_PENDING] — everything is synced but the Dash Wallet →
 *    Shielded L1 funding-evidence gate is closed (shadow-SPV parity
 *    pending); only that direction is blocked, and the toast may show the
 *    live [ShieldedVerificationStatus].
 */
enum class ShieldedBlockedReason { CHAIN_SYNCING, POOL_SYNCING, FUNDING_PENDING }

/**
 * Single UI state of the "Internal transfer" screen (Figma sections
 * 1746:18463 Dash Wallet → Shielded and 1746:18480 Shielded → Dash Wallet,
 * error states 1750:19287, confirmation overlays 1689:15082 / 1746:18481).
 */
data class ShieldedTransferUIState(
    val direction: ShieldedTransferDirection = ShieldedTransferDirection.ToShielded,
    /** Raw keypad text in the currently selected unit. */
    val amountText: String = "0",
    /**
     * True from [onMaxClick][ShieldedTransferViewModel.onMaxClick] until keypad input that
     * actually changes [amountText], a direction swap, a reset or a result dismissal clears it
     * (a currency toggle keeps it). While set, [amount] is pinned to [availableBalance] instead
     * of parsed from [amountText], and [onConfirm][ShieldedTransferViewModel.onConfirm] treats it
     * as the Max intent that allows a fee-adjusted retry — so Max never depends on [amountText]
     * round-tripping through fiat, unlike a plain Dash/fiat equality check would. Max intent is
     * never inferred from [amount] equalling [availableBalance]: only this explicit flag counts.
     * A live balance OR exchange-rate update also re-renders [amountText] from the new [amount]
     * (see [ShieldedTransferViewModel.applyBalanceUpdate] and
     * [ShieldedTransferViewModel.refreshMaxAmountText]) — a balance update for the SELECTED
     * direction in either unit, or a rate update while in fiat mode — so the primary field never
     * lags what [amount] and the confirm sheet already show.
     */
    val maxSelected: Boolean = false,
    /**
     * The exact amount [onCurrencySelected][ShieldedTransferViewModel.onCurrencySelected] was
     * showing when it last re-rendered [amountText] while NOT [maxSelected], or null. A currency
     * toggle must not change the spent amount, but the fiat text it writes is rounded to two
     * decimals ([Fiat.toKeypadStringTwoDecimals]) — re-parsing that text would silently drop
     * precision, so [amount] reads this exact value instead while it is set. Always a
     * direction-independent absolute value (never set here while [maxSelected], which already
     * pins to the live balance and takes priority) — so it survives
     * [onSwapDirection][ShieldedTransferViewModel.onSwapDirection] exactly like a plain typed
     * [amountText] does. [onSwapDirection] also WRITES it, with the old direction's resolved Max
     * amount, in the same update that clears [maxSelected], so a Max selection surviving a
     * currency toggle is not lost to a reparse of the rounded fiat text once the swap clears the
     * flag. A rate update in fiat mode re-renders [amountText] from it, as it does for Max.
     * Otherwise only cleared by an event that also invalidates [amountText]: a keypress that
     * actually changes it, a reset or a result dismissal.
     */
    val pinnedAmount: Dash? = null,
    /** True when the primary entry unit is DASH, false when fiat. */
    val dashMode: Boolean = true,
    val fiatCode: String = "USD",
    /** Fiat value of 1 DASH; null while no exchange rate is known. */
    val rate: Fiat? = null,
    /**
     * The "From: Dash Wallet" display AND the transferable/Max limit — the
     * funds that can be shielded RIGHT NOW.
     *
     * - Pre-cutover: ChainLocked-only L1 balance (via [ChainLockedCoinSelector])
     *   — funds a reorg could still take back are never offered for shielding.
     * - Post-cutover: the SDK's CONFIRMED balance (in-a-block OR InstantSend-
     *   locked). This is exactly what the asset-lock funding selection accepts
     *   (`is_confirmed || is_instantlocked`); unconfirmed non-IS-locked coins
     *   are refused pre-broadcast, so they are excluded here and surfaced via
     *   [pendingWalletBalance] instead.
     */
    val walletBalance: Dash = Dash.ZERO,
    /**
     * The wallet's TOTAL (estimated) L1 balance — used to derive the
     * PRE-cutover [pendingWalletBalance] (`total − chainlocked`); never
     * transferable. Post-cutover pending comes from [cutoverPendingBalance].
     */
    val totalWalletBalance: Dash = Dash.ZERO,
    /**
     * Post-cutover "pending" amount: the SDK's unconfirmed portion (native
     * total − confirmed) — mature mempool funds not yet in a block or
     * InstantSend-locked, which cannot be shielded until they finalize. Fed
     * from the SDK balance split; unused pre-cutover. See [pendingWalletBalance].
     */
    val cutoverPendingBalance: Dash = Dash.ZERO,
    /**
     * True once the cutover balance overlay is active
     * ([de.schildbach.wallet.service.platform.sdk.CutoverUiDataService
     * .sdkTotalBalance] non-null). Post-cutover the ChainLocked-only dashj
     * [walletBalance]/[totalWalletBalance] are frozen (the held dashj wallet
     * never learns of SDK-only receives), so [pendingWalletBalance] switches to
     * the SDK-sourced [cutoverPendingBalance] rather than `total − chainlocked`
     * (which would stick at the whole received amount forever). Conservative
     * `false` default keeps pre-cutover behavior byte-identical.
     */
    val cutoverActive: Boolean = false,
    val shieldedBalance: Dash = Dash.ZERO,
    /** True once the shielded runtime bring-up succeeded. */
    val ready: Boolean = false,
    /**
     * Live [ShieldedSyncStatus] of the shielded pool, mirrored from
     * [ShieldedBalanceService.shieldedSyncStatus]. Conservative
     * [ShieldedSyncStatus.NOT_READY] default until the first emission;
     * gates BOTH directions via [shieldedPoolReady].
     */
    val shieldedSyncStatus: ShieldedSyncStatus = ShieldedSyncStatus.NOT_READY,
    /**
     * [ShieldedBalanceService.shieldedSpendReconciling], mirrored. While set the
     * note store can still count a spend's reserved inputs, so Max FROM the shielded
     * pool is unavailable and no amount from it can continue ([sourceBalanceSendable],
     * the External Send rule).
     */
    val shieldedSpendReconciling: Boolean = false,
    val readyCheckDone: Boolean = false,
    /**
     * True while the dashj L1 chain is synced ([isChainSyncedForTransfer]:
     * the canonical [org.dash.wallet.common.data.entity.BlockchainState
     * .isSynced], OR an idle-synced wallet whose chain tip is current but
     * whose persisted sync percentage was reset by the app restart).
     * Blocks Shielded → Dash Wallet until then; Dash Wallet → Shielded
     * follows its funding gate instead ([chainBlocksDirection]).
     * Conservative `false` default until the first state emission.
     */
    val chainSynced: Boolean = false,
    /** The chain reports a sync failure (no network, engine error). See [chainBlocksDirection]. */
    val chainSyncFailed: Boolean = false,
    /**
     * True while the "Transfers take different times" sheet is open. Auto
     * set once on the user's first visit ([DashPayConfig
     * .SHIELDED_TIMING_INFO_SHOWN]); the info icon re-opens it manually.
     */
    val showTimingInfo: Boolean = false,
    /**
     * True when the Dash Wallet → Shielded direction can fund from the
     * L1 balance (the shadow-SPV parity funding gate). Gates [canContinue]
     * for that direction. Fed LIVE from
     * [ShieldedBalanceService.observeWalletShieldingAvailable] (not the
     * one-shot [ShieldedBalanceService.isWalletShieldingAvailable]
     * snapshot), so the screen re-renders the instant the gate opens.
     */
    val walletShieldingAvailable: Boolean = false,
    /**
     * Live status for the funding-gate toast (the [walletShieldingAvailable]
     * == false while [chainSynced] case) — see [ShieldedVerificationStatus].
     * `null` (flags off / no shadow data) keeps the static fallback copy.
     */
    val verificationStatus: ShieldedVerificationStatus? = null,
    val showConfirm: Boolean = false,
    /**
     * Mirrored LIVE from [ShieldedTransferExecutor.submitState] — the
     * spend runs on the application scope so it survives this screen,
     * and a recreated ViewModel re-attaches to an in-flight Proving or
     * an unacknowledged terminal result. Never written directly.
     */
    val submitState: ShieldedSubmitState = ShieldedSubmitState.Idle,
    /**
     * True once the user dismissed the proving dialog for the current
     * in-flight operation: the spend keeps running on the app scope and
     * the screen shows the inline in-progress state (the Continue button
     * becomes "Sending your transfer…") instead of the modal. Auto-reset
     * whenever [submitState] leaves Proving.
     */
    val provingDismissed: Boolean = false
) {
    /**
     * The entered amount as Dash: [availableBalance] while [maxSelected], [pinnedAmount] while
     * set (a currency toggle's rounded fiat text would otherwise lose precision on re-parse),
     * else parsed from [amountText] (ZERO when unparseable or too large).
     */
    val amount: Dash
        get() = when {
            maxSelected -> availableBalance
            pinnedAmount != null -> pinnedAmount
            dashMode -> parseDashOrNull(amountText) ?: Dash.ZERO
            else -> fiatTextToDashOrNull(amountText, fiatCode, rate) ?: Dash.ZERO
        }

    /** The balance the transfer is drawn from. */
    val availableBalance: Dash
        get() = when (direction) {
            ShieldedTransferDirection.ToShielded -> walletBalance
            ShieldedTransferDirection.FromShielded -> shieldedBalance
        }

    /**
     * The part of the wallet's L1 balance that is NOT yet shieldable, shown as
     * "<amount> pending" under the From "Dash Wallet" row so a freshly funded
     * user understands why the transferable number is smaller.
     *
     * - Pre-cutover: the not-yet-ChainLocked part (`total − chainlocked`,
     *   clamped at zero — the selector universes can transiently disagree while
     *   flows race); waiting for the chainlock resolves it.
     * - Post-cutover ([cutoverActive]): the SDK's unconfirmed portion
     *   ([cutoverPendingBalance] = native total − confirmed) — mature mempool
     *   funds not yet in a block or InstantSend-locked. The asset-lock funding
     *   selection will not spend these and Platform consensus rejects a lock
     *   without an islock or chainlocked height, so they can't be shielded
     *   until they finalize (a block confirms them or an islock arrives).
     */
    val pendingWalletBalance: Dash
        get() = if (cutoverActive) {
            cutoverPendingBalance
        } else {
            Dash((totalWalletBalance.duffs - walletBalance.duffs).coerceAtLeast(0))
        }

    val insufficientFunds: Boolean
        get() = amount.isGreaterThan(availableBalance)

    /**
     * Whether the "Insufficient funds" validation message may be SHOWN.
     *
     * [insufficientFunds] is a live amount-vs-balance comparison, so it stays
     * meaningful only while the user is still composing. Once a submit has left
     * Idle the entered amount is no longer an editable proposal, and the balance
     * it is compared against moves on its own: the moment a transfer broadcasts,
     * the spent output leaves the CONFIRMED balance while the change is still
     * unconfirmed, so the comparison flips true for a transfer that already
     * succeeded.
     *
     * Field evidence (MO-973 report 3, Samsung, 2026-09-11): 0.5 DASH moved to
     * the shielded pool from a 1 DASH wallet, the transfer succeeded, and
     * "Insufficient funds" appeared afterwards. [canContinue] already greys the
     * button out with exactly this submit-state condition; the message had no
     * equivalent guard and was the first branch of the hint/error `when`, so it
     * rendered in every submit state.
     *
     * NotSent is provably pre-broadcast — the user is composing again and a real
     * shortfall must still be shown.
     */
    val showInsufficientFunds: Boolean
        get() = insufficientFunds &&
            (submitState == ShieldedSubmitState.Idle || submitState is ShieldedSubmitState.NotSent)

    /**
     * "You will transfer ~" hint. Always denominated in DASH, both
     * directions — user decision (2026-07-14) superseding the original
     * Figma credits denomination: every balance and transfer amount in the
     * shielded UI shows Dash, consistent with the More-screen balance card.
     * The "~" covers the small pool/withdraw fees.
     */
    val transferHintText: String
        get() = "~ ${amount.toDisplayString()}"

    /** The L1-funding gate only applies to the Dash Wallet → Shielded direction. */
    val directionAvailable: Boolean
        get() = direction == ShieldedTransferDirection.FromShielded || walletShieldingAvailable

    /**
     * Whether an unsynced chain blocks the selected direction.
     *
     * Dash Wallet → Shielded spends L1 funds, and whether those may be spent is the funding
     * gate's answer ([walletShieldingAvailable], the rule every payment uses): closed during the
     * wallet's first scan, open during an ordinary catch-up after it. Asking [chainSynced] on top
     * refused the transfer for all of a catch-up while the service would have made it. So the
     * chain blocks this direction only when the funding gate is closed as well, which keeps the
     * "syncing" message for a first scan. Shielded → Dash Wallet keeps the chain requirement:
     * `replaying` and `isSynced` are unchanged, so it still waits out a catch-up.
     *
     * A reported sync failure ([chainSyncFailed]) blocks both directions whatever the funding
     * gate says: a stalled catch-up leaves the gate open (thepastaclaw on #1721).
     */
    val chainBlocksDirection: Boolean
        get() = chainSyncFailed || (
            !chainSynced &&
                (direction == ShieldedTransferDirection.FromShielded || !walletShieldingAvailable)
            )

    /**
     * True once the shielded pool has caught up ([ShieldedSyncStatus.READY]).
     * Gates BOTH directions:
     *
     * - Dash Wallet → Shielded: both live Ambiguous shield failures happened
     *   while the pool was still SYNCING after app start — the Type 18 shield
     *   transition needs the pool's anchor/note bookkeeping caught up, and an
     *   Ambiguous result is terminal for the user ("may have gone through, do
     *   not retry"), so it must not be risked on a known-stale pool.
     * - Shielded → Dash Wallet: spending notes requires an up-to-date note
     *   set + recorded anchors — a mid-sync view can build the ~30s proof
     *   against already-spent notes or a stale anchor and fail (or land
     *   Ambiguous) after the wait. The available shielded balance itself is
     *   also untrustworthy until READY (it reads 0 during a re-scan).
     */
    val shieldedPoolReady: Boolean
        get() = shieldedSyncStatus == ShieldedSyncStatus.READY

    /**
     * Why the blocked-state toast is showing, or null when no gate blocks
     * (or the initial readiness check has not finished — no toast flash
     * before the first result). See [ShieldedBlockedReason] for the
     * priority order.
     */
    val blockedReason: ShieldedBlockedReason?
        get() = when {
            !readyCheckDone -> null
            !ready || chainBlocksDirection -> ShieldedBlockedReason.CHAIN_SYNCING
            !shieldedPoolReady -> ShieldedBlockedReason.POOL_SYNCING
            !directionAvailable -> ShieldedBlockedReason.FUNDING_PENDING
            else -> null
        }

    /**
     * True while a transfer operation is in flight ([ShieldedSubmitState
     * .Proving]) — regardless of whether the proving dialog is up or was
     * dismissed. The Continue button shows the in-progress state and a
     * second submit is impossible ([canSubmit] excludes Proving, and
     * [ShieldedTransferExecutor.submit] refuses atomically anyway).
     */
    val transferInFlight: Boolean
        get() = submitState == ShieldedSubmitState.Proving

    /**
     * True while the blocked-state status toast must be hidden: a modal
     * overlay is up (confirm/timing sheet, proving dialog, terminal
     * result overlays) or a submit is in flight. A live-updating status
     * line behind the dimmed modal reads as glitchy (live user feedback),
     * and the modals/in-progress button carry their own messaging.
     */
    val blockedToastSuppressed: Boolean
        get() = showConfirm || showTimingInfo ||
            (submitState != ShieldedSubmitState.Idle && submitState !is ShieldedSubmitState.NotSent)

    /**
     * The readiness half of [canContinue] — everything EXCEPT the live amount/rate
     * validation ([insufficientFunds], [amount].isPositive, the fiat-rate gate) and
     * [sourceBalanceSendable]. [onConfirm] guards with this plus [sourceBalanceSendable], not
     * [canContinue]: the amount it submits was captured BEFORE the
     * PIN/biometric wait (see [ShieldedTransferViewModel.onConfirm]'s KDoc), so re-validating
     * it against the LIVE [amount]/[insufficientFunds] here would compare the authorized
     * amount against a balance/rate that already moved on, rejecting a still-fundable submit
     * (or, mirror case, waving through one the live numbers would have blocked).
     */
    val canSubmit: Boolean
        get() = ready && !chainBlocksDirection && shieldedPoolReady && directionAvailable &&
            // NotSent is provably pre-broadcast, so retrying is safe
            (submitState == ShieldedSubmitState.Idle || submitState is ShieldedSubmitState.NotSent)

    /**
     * Whether the source balance may be spent from now: always for Dash Wallet → Shielded; for
     * Shielded → Dash Wallet only while [sendableShieldedBalance] knows it (READY and no spend
     * reconciling) — the External Send rule, where an unknown shielded balance blocks Continue
     * for any amount. Checked live, so a Max selected while READY stops being continuable the
     * moment a reconciliation starts (its [amount] still resolves to the raw [availableBalance],
     * which then can count a spend's reserved inputs) and becomes continuable again once it
     * settles. Gates both [canContinue] and [ShieldedTransferViewModel.onConfirm]: a confirm
     * sheet opened while sendable keeps its captured amount (no live amount re-validation), but
     * it is not submitted while this is false — Confirm closes the sheet instead.
     */
    val sourceBalanceSendable: Boolean
        get() = direction != ShieldedTransferDirection.FromShielded ||
            sendableShieldedBalance(shieldedBalance, shieldedSyncStatus, shieldedSpendReconciling) != null

    val canContinue: Boolean
        get() = canSubmit && sourceBalanceSendable && amount.isPositive && !insufficientFunds &&
            // Not without a fiat value in the currency on show: the number shown is not the amount.
            (dashMode || amount.toFiatAt(rate)?.currencyCode == fiatCode)
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ShieldedTransferViewModel @Inject constructor(
    private val shieldedBalanceService: ShieldedBalanceService,
    walletDataProvider: WalletData,
    private val dashPayConfig: DashPayConfig,
    blockchainStateProvider: BlockchainStateProvider,
    walletUIConfig: WalletUIConfig,
    exchangeRates: ExchangeRatesProvider,
    l1ShadowSyncService: L1ShadowSyncService,
    cutoverUiDataService: CutoverUiDataService,
    private val transferExecutor: ShieldedTransferExecutor
) : ViewModel() {

    companion object {
        private val log = LoggerFactory.getLogger(ShieldedTransferViewModel::class.java)
    }

    private val _uiState = MutableStateFlow(ShieldedTransferUIState())
    val uiState: StateFlow<ShieldedTransferUIState> = _uiState.asStateFlow()

    init {
        // The spend itself lives in the app-scoped ShieldedTransferExecutor
        // so it survives this ViewModel/screen: this mirror re-attaches a
        // recreated screen to an in-flight op (the proving dialog / inline
        // in-progress button shows again instead of a blank form) or to an
        // unacknowledged terminal result. Observation only — re-attaching
        // can NEVER re-submit: submission happens exclusively through
        // onConfirm (a user gesture) and the executor atomically refuses
        // while an operation is in flight or a terminal no-retry state is
        // held. The proving-dialog dismissal is per-operation: it resets
        // whenever the state leaves Proving.
        transferExecutor.submitState
            .onEach { submitState ->
                _uiState.value = _uiState.value.copy(
                    submitState = submitState,
                    provingDismissed = if (submitState == ShieldedSubmitState.Proving) {
                        _uiState.value.provingDismissed
                    } else {
                        false
                    }
                )
            }
            .launchIn(viewModelScope)

        viewModelScope.launch {
            val ready = shieldedBalanceService.ensureShieldedReady()
            _uiState.value = _uiState.value.copy(
                ready = ready,
                readyCheckDone = true
            )
        }

        // L1 funding-evidence gate, LIVE: isWalletShieldingAvailable() is a
        // one-shot snapshot, so reading it once at init left the
        // "Verifying your balance…" toast (blockedReason FUNDING_PENDING)
        // stuck for minutes after the shadow harness had actually reached
        // parity MATCH — the gate only re-opened on screen re-entry. This
        // flow re-derives the gate on every parity probe (~60s) so the
        // screen unblocks by itself. Flag-gated upstream: with the shadow
        // harness off it stays false (inert).
        shieldedBalanceService.observeWalletShieldingAvailable()
            .onEach { _uiState.value = _uiState.value.copy(walletShieldingAvailable = it) }
            .launchIn(viewModelScope)

        // First visit: auto-open the "Transfers take different times"
        // sheet once; dismissal latches the flag (onTimingInfoDismissed).
        viewModelScope.launch {
            val shown = try {
                dashPayConfig.get(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN) == true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.warn("failed to read the timing-info flag; not auto-showing the sheet", e)
                true
            }
            if (!shown) {
                _uiState.value = _uiState.value.copy(showTimingInfo = true)
            }
        }

        // L1 sync gate: both directions stay blocked until the chain is
        // synced. isChainSyncedForTransfer, not the raw isSynced(): on
        // every app start WalletApplication.resetBlockchainSyncProgress()
        // zeroes percentageSync and it only returns to 100 once the
        // service's download tracker fires on a fresh peer connection —
        // an idle-synced wallet (current tip, nothing to download) must
        // not be locked out in the meantime.
        blockchainStateProvider.observeState()
            .onEach { state ->
                _uiState.value = _uiState.value.copy(
                    chainSynced = state.isChainSyncedForTransfer(),
                    chainSyncFailed = state?.syncFailed() == true
                )
            }
            .launchIn(viewModelScope)

        shieldedBalanceService.observeShieldedBalance()
            .onEach { balance ->
                applyBalanceUpdate(ShieldedTransferDirection.FromShielded) { it.copy(shieldedBalance = balance) }
            }
            .launchIn(viewModelScope)

        // Shielded-pool readiness gate: both directions stay blocked until
        // the pool's first sync pass has finished (READY) — see the
        // shieldedPoolReady KDoc for why each direction needs it. Live: the
        // gate opens by itself once the pass lands, no screen re-entry.
        shieldedBalanceService.shieldedSyncStatus
            .onEach { _uiState.value = _uiState.value.copy(shieldedSyncStatus = it) }
            .launchIn(viewModelScope)
        shieldedBalanceService.shieldedSpendReconciling
            .onEach { _uiState.value = _uiState.value.copy(shieldedSpendReconciling = it) }
            .launchIn(viewModelScope)

        // ChainLocked-only wallet balance: re-select whenever the
        // chainlock/best heights move (Room state) or the wallet changes
        // (the observeBalance listener) — see ChainLockedCoinSelector for
        // the fallback decision when no chainlock height is known yet.
        //
        // Bug E: the ChainLocked selector is non-null, so
        // WalletApplication.observeBalance reads the HELD dashj wallet (the
        // overlay only kicks in for the selector-less streams) = ~0 post-cutover.
        // Combine with the SDK's CONFIRMED balance (in-a-block OR InstantSend-
        // locked), preferring it when it exists, so the "From: Dash Wallet"
        // balance AND the transferable/Max limit track exactly the funds the
        // asset-lock funding selection will actually spend post-cutover
        // (`is_confirmed || is_instantlocked`; unconfirmed non-IS-locked coins
        // are refused pre-broadcast, so offering them in Max would produce a
        // confusing "not sent"). IS-locked funds ARE included — they shield
        // immediately via an InstantAssetLockProof at 0 block confirmations.
        // Pre-cutover the SDK side is permanently null, so the ChainLocked
        // value passes through byte-identical.
        blockchainStateProvider.observeState()
            .map { state -> (state?.chainlockHeight ?: 0) to (state?.bestChainHeight ?: 0) }
            .distinctUntilChanged()
            .flatMapLatest { (chainLockHeight, bestChainHeight) ->
                walletDataProvider.observeBalance(
                    coinSelector = ChainLockedCoinSelector(chainLockHeight, bestChainHeight)
                )
            }
            .combine(cutoverUiDataService.sdkConfirmedBalance) { chainLocked, sdkConfirmed ->
                Dash((sdkConfirmed ?: chainLocked).value)
            }
            .onEach { balance ->
                applyBalanceUpdate(ShieldedTransferDirection.ToShielded) { it.copy(walletBalance = balance) }
            }
            .launchIn(viewModelScope)

        // Total balance only feeds the "<amount> pending" explainer line.
        walletDataProvider.observeTotalBalance()
            .onEach { _uiState.value = _uiState.value.copy(totalWalletBalance = Dash(it.value)) }
            .launchIn(viewModelScope)

        // Cutover overlay state: flips pendingWalletBalance onto the
        // SDK-sourced [cutoverPendingBalance] below. Reads the EXPLICIT
        // cutover gate — this used to test `sdkTotalBalance != null`, which is
        // equivalent only by accident of that flow being pinned to null
        // pre-cutover, and would silently change meaning if it ever were not.
        cutoverUiDataService.cutoverActive
            .onEach { _uiState.value = _uiState.value.copy(cutoverActive = it) }
            .launchIn(viewModelScope)

        // Post-cutover "pending" = the SDK's unconfirmed portion (native total −
        // confirmed): mature mempool funds not yet in a block or InstantSend-
        // locked. The asset-lock funding selection will NOT spend these
        // (`is_confirmed || is_instantlocked`), and Platform consensus rejects
        // an asset lock lacking an islock or a chainlocked height — so they are
        // shown as pending, not offered for Max. Resolves when a block confirms
        // the output or an islock arrives (then it rolls into walletBalance).
        // Both feeds come from one native read, so they don't disagree except
        // transiently; the clamp keeps a transient negative at zero.
        combine(
            cutoverUiDataService.sdkTotalBalance,
            cutoverUiDataService.sdkConfirmedBalance
        ) { total, confirmed ->
            if (total != null && confirmed != null) {
                Dash((total.value - confirmed.value).coerceAtLeast(0))
            } else {
                Dash.ZERO
            }
        }
            .distinctUntilChanged()
            .onEach { _uiState.value = _uiState.value.copy(cutoverPendingBalance = it) }
            .launchIn(viewModelScope)

        // Live verification status for the funding-gate toast. Flag-gated
        // upstream: with the shadow harness off, verificationStatus stays
        // UNKNOWN and this maps to null — the static fallback copy.
        combine(
            l1ShadowSyncService.verificationStatus,
            l1ShadowSyncService.progress
        ) { status, progress -> mapVerificationStatus(status, progress) }
            .distinctUntilChanged()
            .onEach { _uiState.value = _uiState.value.copy(verificationStatus = it) }
            .launchIn(viewModelScope)

        // A rate tick in FIAT mode while Max is selected or an amount is pinned needs the same
        // refresh as a balance tick: amountText holds the OLD rate's fiat text, so it diverges
        // from `amount` (the live balance or the pinned one) the same way a stale balance text
        // would. A typed fiat amount keeps its text. Dash mode doesn't depend on the rate.
        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .onEach { code -> _uiState.value = _uiState.value.copy(fiatCode = code) }
            .flatMapLatest(exchangeRates::observeExchangeRate)
            .onEach { rate ->
                val updated = _uiState.value.copy(rate = rate?.fiat)
                val rendered = !updated.dashMode && (updated.maxSelected || updated.pinnedAmount != null)
                val text = if (rendered) updated.amount.toFiatAt(updated.rate)?.toKeypadStringTwoDecimals() else null
                _uiState.value = if (text != null) updated.copy(amountText = text) else updated
            }
            .launchIn(viewModelScope)
    }

    /**
     * Clears per-visit state; called when the screen is (re)entered.
     * The executor decides what a fresh visit may drop: an in-flight
     * Proving and the funds-critical terminal states survive (the mirror
     * re-attaches to them), only stale Success/NotSent leftovers reset.
     */
    fun reset(direction: ShieldedTransferDirection = ShieldedTransferDirection.ToShielded) {
        transferExecutor.clearForNewVisit()
        _uiState.value = _uiState.value.copy(
            direction = direction,
            amountText = "0",
            maxSelected = false,
            pinnedAmount = null,
            dashMode = true,
            showConfirm = false
        )
    }

    fun onKeyInput(key: String) {
        val state = _uiState.value
        if (state.submitState != ShieldedSubmitState.Idle &&
            state.submitState !is ShieldedSubmitState.NotSent
        ) {
            return
        }
        val maxDecimals = if (state.dashMode) 8 else 2
        val newText = processAmountKeyInput(state.amountText, key, maxDecimals)
        val textChanged = newText != state.amountText
        _uiState.value = state.copy(
            amountText = newText,
            // A keypress the keypad itself rejected (e.g. past maxDecimalPlaces) leaves the
            // text unchanged and must not clear the Max intent or the pinned toggle amount.
            maxSelected = if (textChanged) false else state.maxSelected,
            pinnedAmount = if (textChanged) null else state.pinnedAmount
        )
        // typing again clears an inline "not sent" error
        transferExecutor.clearRetryableResult()
    }

    fun onMaxClick() {
        val state = _uiState.value
        // From the pool, Max is unknown while not READY or while a spend reconciles.
        if (!state.sourceBalanceSendable) return
        val text = maxAmountText(state) ?: return
        _uiState.value = state.copy(amountText = text, maxSelected = true, pinnedAmount = null)
        transferExecutor.clearRetryableResult()
    }

    /**
     * [state.availableBalance] formatted for the editable keypad field in [state]'s current
     * unit — the same text [onMaxClick] writes. Null when fiat mode has no rate yet (matching
     * [onMaxClick]'s own early return): the caller leaves [ShieldedTransferUIState.amountText]
     * as-is rather than writing an unparseable or zero-looking value.
     */
    private fun maxAmountText(state: ShieldedTransferUIState): String? =
        if (state.dashMode) {
            state.availableBalance.toKeypadString()
        } else {
            // Two decimals, like every fiat text this screen writes into the editable keypad
            // field, locale-neutral.
            state.availableBalance.toFiatAt(state.rate)?.toKeypadStringTwoDecimals()
        }

    /**
     * Re-renders [updated]'s primary [ShieldedTransferUIState.amountText] from [maxAmountText]
     * when [shouldRefresh] — the Max refresh behind a live balance update ([applyBalanceUpdate];
     * the [walletUIConfig] rate observer in `init` does the same for a new rate), so the
     * primary field never lags what [ShieldedTransferUIState.amount] (and the confirm sheet)
     * already show. A null [maxAmountText] (no rate yet) leaves the text as-is.
     * [ShieldedTransferUIState.maxSelected] and [ShieldedTransferUIState.pinnedAmount] are left
     * untouched — a keypress still edits the now-current text normally afterwards.
     */
    private fun refreshMaxAmountText(
        updated: ShieldedTransferUIState,
        shouldRefresh: Boolean
    ): ShieldedTransferUIState =
        if (shouldRefresh) {
            maxAmountText(updated)?.let { updated.copy(amountText = it) } ?: updated
        } else {
            updated
        }

    /**
     * Applies a live balance update for [direction] via [update], then re-renders the primary
     * amount text via [refreshMaxAmountText] while [ShieldedTransferUIState.maxSelected] is set
     * for that SAME direction. A balance update for the direction NOT currently selected only
     * updates its stored balance; it has no visible amount to refresh yet.
     */
    private fun applyBalanceUpdate(
        direction: ShieldedTransferDirection,
        update: (ShieldedTransferUIState) -> ShieldedTransferUIState
    ) {
        val updated = update(_uiState.value)
        _uiState.value = refreshMaxAmountText(updated, updated.maxSelected && updated.direction == direction)
    }

    /**
     * Toggle DASH ↔ fiat entry, converting the current amount (Figma "Enter in fiat");
     * keeps [ShieldedTransferUIState.maxSelected]. The fiat text is rounded to two decimals like
     * the rest of the app, so [ShieldedTransferUIState.pinnedAmount] captures the exact amount
     * being displayed — a toggle must never change what gets spent. Only set while NOT
     * [ShieldedTransferUIState.maxSelected] (which already pins to the live balance and takes
     * priority): that keeps pinnedAmount a direction-independent absolute value whenever it is
     * set, so [onSwapDirection] can carry it across a swap exactly like it already does for a
     * plain typed [ShieldedTransferUIState.amountText].
     */
    fun onCurrencySelected(dashMode: Boolean) {
        val state = _uiState.value
        if (state.dashMode == dashMode) return
        val amount = state.amount
        if (amount.isZero) {
            _uiState.value = state.copy(dashMode = dashMode, amountText = "0", pinnedAmount = null)
            return
        }
        val text = if (dashMode) {
            amount.toKeypadString()
        } else {
            amount.toFiatAt(state.rate)?.toKeypadStringTwoDecimals() ?: return
        }
        _uiState.value = state.copy(
            dashMode = dashMode,
            amountText = text,
            pinnedAmount = if (state.maxSelected) null else amount
        )
    }

    /**
     * The btn-reverse between the From/To rows (Figma 1687:13660). [maxSelected] never survives a
     * swap (Max in one direction must not silently become Max of the other side's balance), but
     * the amount it resolved to must: while [maxSelected], [pinnedAmount] is pinned to
     * [ShieldedTransferUIState.amount] (the old direction's resolved Max, i.e. its
     * [ShieldedTransferUIState.availableBalance]) in the same update that clears the flag,
     * otherwise clearing [maxSelected] alone would leave a rounded fiat [amountText] to be
     * re-parsed and silently drift the spent amount. Otherwise [pinnedAmount] is left as-is,
     * exactly like the plain typed [ShieldedTransferUIState.amountText] it stands in for.
     */
    fun onSwapDirection() {
        val state = _uiState.value
        val direction = when (state.direction) {
            ShieldedTransferDirection.ToShielded -> ShieldedTransferDirection.FromShielded
            ShieldedTransferDirection.FromShielded -> ShieldedTransferDirection.ToShielded
        }
        _uiState.value = state.copy(
            direction = direction,
            maxSelected = false,
            pinnedAmount = if (state.maxSelected) state.amount else state.pinnedAmount
        )
        transferExecutor.clearRetryableResult()
    }

    fun onContinue() {
        if (_uiState.value.canContinue) {
            _uiState.value = _uiState.value.copy(showConfirm = true)
        }
    }

    fun onDismissConfirm() {
        _uiState.value = _uiState.value.copy(showConfirm = false)
    }

    /** Manual re-open of the timing sheet (nav-bar info icon). */
    fun onShowTimingInfo() {
        _uiState.value = _uiState.value.copy(showTimingInfo = true)
    }

    /**
     * Timing sheet dismissed — latch [DashPayConfig.SHIELDED_TIMING_INFO_SHOWN]
     * so the auto-show never happens again (idempotent on manual re-opens).
     */
    fun onTimingInfoDismissed() {
        _uiState.value = _uiState.value.copy(showTimingInfo = false)
        viewModelScope.launch {
            try {
                dashPayConfig.set(DashPayConfig.SHIELDED_TIMING_INFO_SHOWN, true)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log.warn("failed to persist the timing-info flag", e)
            }
        }
    }

    /**
     * Hands the spend to the app-scoped [ShieldedTransferExecutor] so it
     * survives this screen: "Dash Wallet → Shielded" is the L1 asset-lock
     * pipeline ([ShieldedBalanceService.shieldFromWallet]); "Shielded →
     * Dash Wallet" is the Type 19 withdraw. The executor maps the
     * SdkWriteResult contract onto [ShieldedSubmitState] (mirrored here)
     * and announces terminal outcomes to a user who left the screen —
     * see the executor KDoc. Single-attempt semantics unchanged: the
     * executor atomically refuses unless it is Idle/NotSent.
     *
     * [confirmedAmount] is the amount the user actually authorized — resolved by the caller
     * BEFORE the PIN/biometric prompt, not re-read from [uiState] here: while [ShieldedTransferUIState
     * .maxSelected] is set, [ShieldedTransferUIState.amount] tracks the LIVE balance, which can move
     * during the authentication wait. Submitting a value re-derived after that wait could silently
     * spend more or less than what the user confirmed.
     *
     * The guard below is [ShieldedTransferUIState.canSubmit] (readiness only), NOT
     * [ShieldedTransferUIState.canContinue]: `canContinue` also re-validates the LIVE editor
     * proposal (`amount`, `insufficientFunds`, the fiat-rate gate), which can diverge from
     * [confirmedAmount] by the time authentication returns (a rate/balance tick mid-wait) and
     * would then silently refuse to submit an amount the user already authorized and that is
     * still fundable. A [confirmedAmount] that the live balance can no longer cover is instead
     * rejected pre-broadcast by the executor/service and surfaces as [ShieldedSubmitState.NotSent] —
     * it must not be re-checked here.
     *
     * The readiness rule IS enforced here, though: [ShieldedTransferUIState.sourceBalanceSendable]
     * (Shielded → Dash Wallet only while the shielded balance is READY and no spend reconciles).
     * It says nothing about the amount, only whether the shielded inputs are known at all, so a
     * sheet opened before a reconciliation started cannot submit against inputs it treats as unknown.
     *
     * Refusals: with no sheet up, a non-positive amount, or a submit already in flight
     * ([ShieldedSubmitState] other than Idle/NotSent — the double-submit half of `canSubmit`)
     * nothing changes. Any other readiness failure (`canSubmit` — e.g. the pool left READY while
     * the sheet was open — or [ShieldedTransferUIState.sourceBalanceSendable]) closes the sheet,
     * so the user lands back on the editor (Continue disabled, the blocked reason shown) instead
     * of re-authenticating against a Confirm that does nothing.
     */
    fun onConfirm(confirmedAmount: Dash) {
        val state = _uiState.value
        val submitInFlight = state.submitState != ShieldedSubmitState.Idle &&
            state.submitState !is ShieldedSubmitState.NotSent
        if (!state.showConfirm || !confirmedAmount.isPositive || submitInFlight) return
        if (!state.canSubmit || !state.sourceBalanceSendable) {
            _uiState.value = state.copy(showConfirm = false)
            return
        }
        _uiState.value = state.copy(showConfirm = false)
        // Confirming the full available balance means "spend everything":
        // the exact fee is unknowable here in either direction (the
        // Rust-computed note-selection fee FromShielded; the L1 asset-lock
        // fee ToShielded), so the executor may retry ONCE with a
        // fee-adjusted amount instead of failing the Max flow — see
        // [ShieldedTransferExecutor.submit]. Max intent comes ONLY from the explicit
        // [ShieldedTransferUIState.maxSelected] flag, never inferred from an amount equalling
        // the balance: a manually typed figure is never treated as a Max spend.
        val isMaxSpend = state.maxSelected
        if (!transferExecutor.submit(state.direction, confirmedAmount, isMaxSpend)) {
            log.warn("shielded transfer submit refused — an operation is already in flight")
        }
    }

    /**
     * The proving dialog's dismiss action: hides the modal only — the
     * spend keeps running on the app scope and the screen shows the
     * inline in-progress state until the operation finishes.
     */
    fun onDismissProving() {
        if (_uiState.value.submitState == ShieldedSubmitState.Proving) {
            _uiState.value = _uiState.value.copy(provingDismissed = true)
        }
    }

    /** Dismisses a terminal result overlay (Success / MayHaveGoneThrough). */
    fun onResultHandled() {
        transferExecutor.acknowledge()
        _uiState.value = _uiState.value.copy(amountText = "0", maxSelected = false, pinnedAmount = null)
    }
}

/**
 * The chain-tip freshness window that counts as "synced" when the recorded
 * sync percentage is stale — the same 1-hour rule BlockchainServiceImpl
 * applies when deciding whether to show its "syncing" notification
 * (blocks target ~2.5 min, so a current tip is always well inside it).
 */
internal const val CHAIN_TIP_FRESHNESS_MS = 60L * 60 * 1000
/**
 * The transfer screens' L1 sync gate.
 *
 * [BlockchainState.isSynced] alone (`!replaying && percentageSync == 100 &&
 * !syncFailed()`) is NOT reliable for an idle-synced wallet:
 * `WalletApplication.onCreate` calls `resetBlockchainSyncProgress()` on every
 * app start, zeroing the persisted `percentageSync`, and only the blockchain
 * service's download tracker (`progress`/`doneDownload`, which need a fresh
 * peer connection to fire) ever sets it back to 100. Until that happens a
 * fully synced wallet sits at `percentageSync == 0` and `isSynced()` returns
 * false. So a state whose chain tip is current (best-chain date within
 * [CHAIN_TIP_FRESHNESS_MS], not replaying, no network impediment) also
 * passes — mirroring the freshness rule the service itself uses for its
 * sync notification. `null` (no persisted state yet) stays blocked.
 */
internal fun BlockchainState?.isChainSyncedForTransfer(
    nowMillis: Long = System.currentTimeMillis()
): Boolean {
    if (this == null) return false
    if (isSynced()) return true
    val tipTime = bestChainDate?.time ?: return false
    return !replaying && !syncFailed() && nowMillis - tipTime < CHAIN_TIP_FRESHNESS_MS
}
