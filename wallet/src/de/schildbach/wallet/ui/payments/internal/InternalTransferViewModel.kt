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

package de.schildbach.wallet.ui.payments.internal

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.service.platform.sdk.CoreTopUpRoute
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendServiceImpl
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.InternalTransferPair
import de.schildbach.wallet.service.platform.sdk.InternalTransferService
import de.schildbach.wallet.service.platform.sdk.InternalTransferSupport
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlanner
import de.schildbach.wallet.service.platform.sdk.coreTopUpMinimumAmount
import de.schildbach.wallet.service.platform.sdk.dashToCredits
import de.schildbach.wallet.service.platform.sdk.defaultInternalTransferPair
import de.schildbach.wallet.service.platform.sdk.hasShieldedLeg
import de.schildbach.wallet.service.platform.sdk.internalTransferSupport
import de.schildbach.wallet.service.platform.sdk.isShieldedBalance
import de.schildbach.wallet.service.platform.sdk.needsIdentity
import de.schildbach.wallet.service.platform.sdk.maxBoundsAmount
import de.schildbach.wallet.service.platform.sdk.minimumSendAmount
import de.schildbach.wallet.service.platform.sdk.pickerBalances
import de.schildbach.wallet.service.platform.sdk.balanceAllowedInMode
import de.schildbach.wallet.service.platform.sdk.shieldedPaySourceOf
import de.schildbach.wallet.service.platform.sdk.shieldedSpendKindFor
import de.schildbach.wallet.ui.payments.send.AmountEntryProblem
import de.schildbach.wallet.ui.payments.send.ExternalSendStatus
import de.schildbach.wallet.ui.payments.send.amountEntryProblem
import de.schildbach.wallet.ui.payments.send.isTopUpMinimumRefusal
import de.schildbach.wallet.ui.payments.username.PlanKey
import de.schildbach.wallet.ui.payments.username.PlanReading
import de.schildbach.wallet.ui.payments.username.dashOfCredits
import de.schildbach.wallet.ui.payments.username.feeDashOf
import de.schildbach.wallet.ui.payments.username.maxCreditsOf
import de.schildbach.wallet.ui.shielded.fiatTextToDashOrNull
import de.schildbach.wallet.ui.shielded.isShownAsFiat
import de.schildbach.wallet.ui.shielded.parseDashOrNull
import de.schildbach.wallet.ui.shielded.toFiatAt
import de.schildbach.wallet.ui.shielded.toKeypadString
import de.schildbach.wallet.ui.shielded.toKeypadStringTwoDecimals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.ui.enter_amount.processAmountKeyInput
import org.dash.wallet.common.util.readRetryDelayMs
import javax.inject.Inject

/** Which balance picker sheet is open. */
enum class InternalTransferPicker { FROM, TO }

/**
 * The confirm sheet: [request] is exactly what Confirm sends. [fee] null with [feeLoading] false
 * means the fee cannot be known before the transfer (never fabricated). The fee is paid on top. Out
 * of a shielded balance it is the exact cost of the request's plan, known when the sheet opens.
 */
data class InternalTransferConfirm(
    val request: InternalTransferRequest,
    val fee: FeeEstimate? = null,
    val feeLoading: Boolean = true
) {
    /**
     * What the To balance receives: the amount. A withdrawal to Core, a Shielded → Core Max
     * included, withdraws the asset unlock's Core fee on top of it (out of a shielded balance, as
     * the plan quotes it: [ShieldedSpendPlan.Planned]).
     */
    val recipientAmount: Dash
        get() = request.amount

    /**
     * What leaves the From balance: the amount plus the fee (for a withdrawal to Core the estimate
     * includes the Core fee), null while the fee is unknown.
     */
    val total: Dash? get() = fee?.let { recipientAmount + it.fee }
}

/**
 * Single UI state of the Advanced-mode Internal tab (MO-1125).
 *
 * @property shieldedEnabled `USE_KOTLIN_SDK_SHIELDED`; null = unknown (not read yet, or unreadable):
 *   Shielded pairs are disabled, but a chosen Shielded pair is kept.
 * @property hasIdentity null = unknown: Identity is hidden.
 * @property advancedMode the Settings "Advanced mode" switch; null until first read. Off (or
 *   unread) is Basic mode, which offers Core and Shielded only ([balanceAllowedInMode]).
 * @property pairChosenByUser the user changed From/To; until then the default pair
 *   ([defaultInternalTransferPair]) follows the inputs as they arrive.
 * @property balance the From balance; null = unknown (never 0), and it blocks Continue.
 * @property maxSendable null = unknown: Max is unavailable and [balance] bounds the amount, except
 *   for a pair whose Max is its bound ([maxBoundsAmount]: Platform → Core / Identity), where
 *   unknown blocks Continue. Not read out of a shielded balance ([maxAvailable] is its plan's).
 * @property amountPlan out of a shielded balance ([isPlanned]), the plan of the typed amount, and
 *   [maxPlan] that of Max ([ShieldedSpendAmount.SweepAll]); each is used only while its [PlanKey]
 *   is the current one ([currentPlan], [currentMaxPlan]). Null for every other pair.
 * @property sendingHidden the user closed the sending overlay of a shielded leg; the transfer
 *   continues and the form stays disabled until its outcome. Reset when the status changes.
 * @property pinnedAmount the exact amount while [amountText] is only its rendering (see the
 *   External Send's `pinnedAmount`).
 * @property confirmRefused Confirm was refused because the captured request no longer fits the
 *   balance or pair (see [InternalTransferViewModel.confirmedRequest]); the sheet was closed and
 *   the form says so until the user edits it or continues again.
 * @property coreTopUpRoute for Core → Identity, what a top-up of the user's own identity would do
 *   now ([InternalTransferService.coreTopUpRoute]): a new lock is held to the top-up minimum
 *   ([coreTopUpMinimumAmount]). Null until read (treated as unknown: no minimum, the transfer
 *   decides) and for every other pair.
 * @property lockScreenShown the app's lock screen covers the activity: the outcome is not shown,
 *   nor acknowledged, until the wallet is unlocked, and Back does not close the covered sheets or
 *   outcome (see [InternalTransferViewModel.onLockScreen]).
 */
data class InternalTransferUIState(
    val from: SendBalance = SendBalance.CORE,
    val to: SendBalance = SendBalance.SHIELDED,
    val pairChosenByUser: Boolean = false,
    val shieldedEnabled: Boolean? = null,
    val hasIdentity: Boolean? = null,
    val advancedMode: Boolean? = null,
    val amountText: String = "0",
    val dashMode: Boolean = true,
    val maxAmount: Dash? = null,
    val pinnedAmount: Dash? = null,
    val fiatCode: String? = null,
    val rate: Fiat? = null,
    val balance: Dash? = null,
    val maxSendable: Dash? = null,
    val amountPlan: PlanReading? = null,
    val maxPlan: PlanReading? = null,
    val picker: InternalTransferPicker? = null,
    val confirm: InternalTransferConfirm? = null,
    val status: ExternalSendStatus = ExternalSendStatus.Idle,
    val sendingHidden: Boolean = false,
    val confirmRefused: Boolean = false,
    val coreTopUpRoute: CoreTopUpRoute? = null,
    val lockScreenShown: Boolean = false
) {
    val pair: InternalTransferPair get() = InternalTransferPair(from, to)

    /** The form can be edited: no transfer running or unacknowledged. */
    val formEditable: Boolean get() = status == ExternalSendStatus.Idle

    /**
     * The balances the pickers list, in order; Identity and Identity Shielded only for a user
     * known to have an identity, and only the balances this mode offers ([pickerBalances]).
     */
    val balances: List<SendBalance>
        get() = pickerBalances(hasIdentity, advancedMode == true, includeIdentityShielded = true)

    val support: InternalTransferSupport
        get() = supportIn(from, to)

    /** [internalTransferSupport], and [InternalTransferSupport.ADVANCED_ONLY] for a side this mode does not offer. */
    private fun supportIn(from: SendBalance, to: SendBalance): InternalTransferSupport =
        if (!balanceAllowedInMode(from, advancedMode == true) || !balanceAllowedInMode(to, advancedMode == true)) {
            InternalTransferSupport.ADVANCED_ONLY
        } else {
            internalTransferSupport(from, to, shieldedEnabled == true, hasIdentity == true)
        }

    /**
     * Whether picking [balance] in [picker] leads to a supported pair (picking the other side's
     * balance swaps them, AC4). The current selection is always pickable (a no-op).
     */
    fun pickable(picker: InternalTransferPicker, balance: SendBalance): Boolean {
        val result = when (picker) {
            InternalTransferPicker.FROM -> if (balance == from) return true else pair.withFrom(balance)
            InternalTransferPicker.TO -> if (balance == to) return true else pair.withTo(balance)
        }
        return supportIn(result.from, result.to) == InternalTransferSupport.SUPPORTED
    }

    val isMax: Boolean get() = maxAmount != null

    /** The amount in Dash (fiat converted at [rate]); zero when unparseable, too large or no rate. */
    val amount: Dash
        get() = maxAmount ?: pinnedAmount ?: if (dashMode) {
            parseDashOrNull(amountText) ?: Dash.ZERO
        } else {
            fiatCode?.let { code -> fiatTextToDashOrNull(amountText, code, rate) } ?: Dash.ZERO
        }

    /** The amount in the other currency, '.'-separated for the amount page; null without a fiat value. */
    val secondaryAmountText: String?
        get() = if (dashMode) {
            amount.toFiatAt(rate)?.toKeypadStringTwoDecimals()
        } else {
            amount.toKeypadString()
        }

    /**
     * Out of a shielded balance (Shielded or Identity Shielded): the SDK's plan of the spend is its
     * exact fee and Max, and Continue needs one for exactly the amount, pair and balance on show.
     */
    val isPlanned: Boolean get() = isShieldedBalance(from)

    /** What [amount] is planned for on this pair now; null when it is not [isPlanned] or cannot be sent anyway. */
    private fun planKeyOf(amount: ShieldedSpendAmount): PlanKey? {
        val source = shieldedPaySourceOf(from) ?: return null
        val known = balance ?: return null
        if (support != InternalTransferSupport.SUPPORTED) return null
        return PlanKey(source, amount, known, kind = shieldedSpendKindFor(to))
    }

    /** What Max is planned for now: null while the balance is not known. */
    val maxPlanKey: PlanKey? get() = planKeyOf(ShieldedSpendAmount.SweepAll)

    val currentMaxPlan: ShieldedSpendPlan?
        get() = maxPlan?.takeIf { it.key == maxPlanKey }?.plan

    /**
     * What the typed amount is planned for now: null for a zero amount, one above the balance
     * (insufficient whatever the fee) or below the pair's minimum, and for a Max ([currentMaxPlan]).
     */
    val amountPlanKey: PlanKey?
        get() {
            if (!isPlanned || isMax) return null
            val amount = amount
            if (!amount.isPositive || balance?.let { amount.isGreaterThan(it) } != false) return null
            if (minimumAmount?.let { amount.isLessThan(it) } == true) return null
            val credits = try {
                dashToCredits(amount)
            } catch (e: ArithmeticException) {
                return null // more credits than a Long holds: never planned
            }
            return planKeyOf(ShieldedSpendAmount.Exact(credits))
        }

    /** The plan of what Continue would send: the Max plan for a Max, else the typed amount's. */
    val currentPlan: ShieldedSpendPlan?
        get() = if (isMax) currentMaxPlan else amountPlan?.takeIf { it.key == amountPlanKey }?.plan

    /**
     * The Max offered; null while unknown. Out of a shielded balance, what the current Max plan
     * delivers: with several notes not the balance minus one fee, and with more notes than one
     * transition can spend, the most one can.
     */
    val maxAvailable: Dash?
        get() = if (isPlanned) {
            (currentMaxPlan as? ShieldedSpendPlan.Planned)?.let { dashOfCredits(it.recipientCredits) }
        } else {
            maxSendable
        }

    /** The planner says the source cannot pay the amount and its fee. */
    private val planInsufficient: Boolean
        get() = when (val plan = currentPlan) {
            ShieldedSpendPlan.InsufficientFunds -> true
            is ShieldedSpendPlan.Planned -> balance?.let { plan.totalDebitedCredits > maxCreditsOf(it) } == true
            else -> false
        }

    /**
     * There is nothing to plan from now, or the plan failed (too many notes included; above a known
     * Max that is [insufficientBalance] first): the fee is not known, and Continue
     * (with no amount yet, Max) waits while it is planned again.
     */
    val feeUnavailable: Boolean
        get() = when (if (amount.isPositive) currentPlan else currentMaxPlan) {
            ShieldedSpendPlan.Unavailable, ShieldedSpendPlan.Failed, ShieldedSpendPlan.TooManyNotes -> true
            else -> false
        }

    /**
     * What the amount may not exceed: Max (balance minus fee) when known, else the balance; for a
     * pair whose Max is its bound ([maxBoundsAmount]) Max only (null blocks): the balance would
     * overstate what the send accepts. The same for a Max and a typed amount: a Shielded → Core Max
     * is what the recipient receives, the Core fee withdrawn on top as for a typed amount.
     */
    val limit: Dash?
        get() = if (maxBoundsAmount(from, to)) maxAvailable else maxAvailable ?: balance

    /**
     * AC7: the amount is above [limit], or above the known From [balance] even while [limit] is
     * unknown (a pair whose Max is its bound, with that Max not read): no pair can transfer more
     * than the From balance holds; or its plan says the source cannot pay it and its fee. Shown as
     * "Insufficient funds" and blocks Continue.
     */
    val insufficientBalance: Boolean
        get() = limit?.let { amount.isGreaterThan(it) } == true ||
            balance?.let { amount.isGreaterThan(it) } == true ||
            planInsufficient

    /**
     * The least amount the pair accepts ([minimumSendAmount]), or for a Core top-up that builds a
     * new lock the top-up minimum ([coreTopUpMinimumAmount]); null without one.
     */
    val minimumAmount: Dash?
        get() = minimumSendAmount(from, to) ?: coreTopUpMinimumAmount(from, to, coreTopUpRoute)

    /** Why Continue is blocked for the amount entered, shown under the cards ([amountEntryProblem]). */
    val amountProblem: AmountEntryProblem? get() = amountEntryProblem(amount, insufficientBalance, minimumAmount)

    /**
     * In fiat only while the number on show stands for the amount ([isShownAsFiat]).
     */
    val canContinue: Boolean
        get() = support == InternalTransferSupport.SUPPORTED &&
            amount.isPositive &&
            balance != null &&
            limit != null &&
            !insufficientBalance &&
            amountProblem == null &&
            (!isPlanned || currentPlan is ShieldedSpendPlan.Planned) &&
            (dashMode || amount.isShownAsFiat(amountText, fiatCode, rate)) &&
            formEditable
}

/**
 * The Advanced-mode Internal tab (MO-1125): pick From and To among the user's own balances, an
 * amount, then confirm → PIN/biometric (the fragment) → [InternalTransferExecutor]. Nothing
 * optimistic: the transfer state is mirrored from the executor.
 *
 * Out of a shielded balance the [ShieldedSpendPlanner] decides the exact fee and the Max, as for a
 * payment to a username: whenever the pair, the amount or the balance changes the plan is made
 * again and the old one is dropped ([PlanKey]), and the plan on show at Continue is the one the
 * transfer runs. One that no longer holds sends nothing: it is planned and confirmed again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class InternalTransferViewModel @Inject constructor(
    private val service: InternalTransferService,
    private val executor: InternalTransferExecutor,
    private val planner: ShieldedSpendPlanner,
    walletUIConfig: WalletUIConfig,
    exchangeRates: ExchangeRatesProvider,
    private val savedState: SavedStateHandle
) : ViewModel() {

    companion object {
        internal const val KEY_FROM = "internal_transfer_from"
        internal const val KEY_TO = "internal_transfer_to"
        internal const val KEY_PAIR_CHOSEN = "internal_transfer_pair_chosen"
        internal const val KEY_AMOUNT = "internal_transfer_amount"
        internal const val KEY_DASH_MODE = "internal_transfer_dash_mode"
        internal const val KEY_MAX_DUFFS = "internal_transfer_max_duffs"
        internal const val KEY_PINNED_DUFFS = "internal_transfer_pinned_duffs"

        private const val DASH_DECIMALS = 8
        private const val FIAT_DECIMALS = 2
    }

    private val _uiState = MutableStateFlow(InternalTransferUIState())
    val uiState: StateFlow<InternalTransferUIState> = _uiState.asStateFlow()

    private var balanceJob: Job? = null
    private var balanceGeneration = 0
    private var topUpRouteJob: Job? = null
    private var topUpRouteGeneration = 0

    /**
     * The page is on show ([onPageVisible]): the From balance and Max are read (Platform and
     * identity balances by polling) only then. The transfer itself is app-scoped and unaffected.
     */
    private var pageVisible = false

    /**
     * The balance / Max on show were read before the page was last hidden and kept only for an
     * open confirm sheet ([onPageVisible]); each flag clears on that value's first emission
     * after the page shows again. A sheet closed without a submission while one is still set
     * drops that value ([dropRetainedValues]), so Continue and Max wait for the re-read.
     */
    private var balanceRetained = false
    private var maxRetained = false
    private var feeJob: Job? = null
    private var planJob: Job? = null

    init {
        restore()
        restartPlanning()

        service.observeShieldedEnabled()
            .onEach { enabled ->
                _uiState.update { it.copy(shieldedEnabled = enabled) }
                reconcilePair()
            }
            .launchIn(viewModelScope)

        service.observeHasIdentity()
            .onEach { has ->
                _uiState.update { it.copy(hasIdentity = has) }
                reconcilePair()
            }
            .launchIn(viewModelScope)

        // A failed read emits false: Basic mode.
        walletUIConfig.observeAdvancedMode()
            .distinctUntilChanged()
            .onEach { advanced ->
                _uiState.update { it.copy(advancedMode = advanced) }
                // A running or unacknowledged transfer keeps the pair it shows; the mode is
                // applied once the form is editable again (executor status collector below).
                if (_uiState.value.formEditable) applyModeToForm()
            }
            .launchIn(viewModelScope)

        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .onEach(::onCurrencyChanged)
            .flatMapLatest(exchangeRates::observeExchangeRate)
            .onEach { rate -> onRateChanged(rate?.fiat) }
            .launchIn(viewModelScope)

        executor.state
            .onEach { execution ->
                val status = when (execution) {
                    InternalTransferExecution.Restoring -> ExternalSendStatus.Restoring
                    InternalTransferExecution.InterruptedByRestart ->
                        ExternalSendStatus.Done(ExternalSendResult.MayHaveGoneThrough, afterRestart = true)
                    InternalTransferExecution.Idle -> ExternalSendStatus.Idle
                    // An outcome being dismissed: no dialog, nothing can be sent yet.
                    InternalTransferExecution.Acknowledging -> ExternalSendStatus.Restoring
                    is InternalTransferExecution.Sending -> ExternalSendStatus.Sending(
                        hasShieldedLeg(execution.request.from, execution.request.to)
                    )
                    is InternalTransferExecution.Finished -> if (returnsToAmount(execution)) {
                        ExternalSendStatus.Idle
                    } else {
                        ExternalSendStatus.Done(execution.result)
                    }
                }
                val wasEditable = _uiState.value.formEditable
                _uiState.update {
                    it.copy(status = status, sendingHidden = it.sendingHidden && status is ExternalSendStatus.Sending)
                }
                if (execution is InternalTransferExecution.Finished && returnsToAmount(execution)) {
                    onTopUpMinimumRefused()
                }
                // A planned transfer that was not sent: its plan may no longer hold, with the
                // amount and balance (so the key) still the same. Planned anew for the next Continue.
                if (execution is InternalTransferExecution.Finished &&
                    execution.request.plan != null && execution.result is ExternalSendResult.NotSent
                ) {
                    restartPlanning()
                }
                // Back to editing: a mode switch made while the transfer ran applies now.
                if (!wasEditable && _uiState.value.formEditable && _uiState.value.advancedMode != null) {
                    applyModeToForm()
                }
            }
            .launchIn(viewModelScope)
    }

    /**
     * The page became visible (the selected tab of a started activity) or stopped being so.
     * Hidden, the balance and Max reads stop and both become unknown (null), so Continue and
     * Max stay off until the page shows again and they are re-read: a value read before the
     * page was hidden is never acted on. The typed amount and a chosen Max are kept. Not while
     * a confirm sheet is open: authentication (biometric, device credential) can pause the page,
     * and [submit] re-validates the captured request against these values as soon as it returns;
     * they are re-read on resume all the same, and the service re-checks every transfer anyway.
     * Kept values are dropped if the sheet closes before they are re-read ([dropRetainedValues]).
     */
    fun onPageVisible(visible: Boolean) {
        if (pageVisible == visible) return
        pageVisible = visible
        if (visible) {
            restartBalance()
        } else {
            balanceJob?.cancel()
            balanceJob = null
            ++balanceGeneration
            val keep = _uiState.value.confirm != null
            // An open sheet keeps its route read: Confirm re-checks the minimum with it
            // ([stillValid]). Without a sheet the read stops and is redone when the page shows.
            if (!keep) {
                topUpRouteJob?.cancel()
                topUpRouteJob = null
                ++topUpRouteGeneration
            }
            balanceRetained = keep
            maxRetained = keep
            _uiState.update { if (it.confirm != null) it else it.copy(balance = null, maxSendable = null) }
        }
    }

    /**
     * Drop the plans and plan what is on show anew, one plan per key: a new key cancels the plan
     * being made for the old one.
     */
    private fun restartPlanning() {
        planJob?.cancel()
        _uiState.update { it.copy(amountPlan = null, maxPlan = null) }
        planJob = viewModelScope.launch {
            launch {
                _uiState.map { it.maxPlanKey }.distinctUntilChanged().collectLatest { key ->
                    _uiState.update { it.copy(maxPlan = key?.let { asked -> PlanReading(asked, null) }) }
                    if (key != null) planUntilKnown(key) { plan -> onMaxPlanned(PlanReading(key, plan)) }
                }
            }
            launch {
                _uiState.map { it.amountPlanKey }.distinctUntilChanged().collectLatest { key ->
                    _uiState.update { it.copy(amountPlan = key?.let { asked -> PlanReading(asked, null) }) }
                    if (key != null) {
                        planUntilKnown(key) { plan -> _uiState.update { it.copy(amountPlan = PlanReading(key, plan)) } }
                    }
                }
            }
        }
    }

    /**
     * Plan [key] and [publish] the answer. One that is not known ([ShieldedSpendPlan.Unavailable],
     * [ShieldedSpendPlan.Failed] or [ShieldedSpendPlan.TooManyNotes]) is published and asked again
     * ([readRetryDelayMs]) until it is: the account can become ready with its balance reading the
     * same, and then no new key asks for it. Its collector cancels it when the key changes.
     */
    private suspend fun planUntilKnown(key: PlanKey, publish: (ShieldedSpendPlan) -> Unit) {
        var attempt = 0L
        while (true) {
            val plan = planner.plan(key.source, key.amount, key.kind)
            publish(plan)
            when (plan) {
                ShieldedSpendPlan.Unavailable, ShieldedSpendPlan.Failed, ShieldedSpendPlan.TooManyNotes -> Unit
                ShieldedSpendPlan.InsufficientFunds, is ShieldedSpendPlan.Planned -> return
            }
            delay(readRetryDelayMs(attempt++))
        }
    }

    /** A Max on show follows its new plan: the amount shown is what the plan delivers. */
    private fun onMaxPlanned(reading: PlanReading) {
        _uiState.update {
            val planned = it.copy(maxPlan = reading)
            val max = planned.maxAvailable
            if (!planned.isMax || max == null) {
                planned
            } else {
                planned.copy(maxAmount = max, amountText = displayTextFor(max, planned.dashMode, planned.rate))
            }
        }
        saveAmount()
    }

    /** Process restore: the pair the user chose and the amount. */
    private fun restore() {
        val from = savedState.get<String>(KEY_FROM)?.let(::balanceOrNull)
        val to = savedState.get<String>(KEY_TO)?.let(::balanceOrNull)
        val chosen = savedState.get<Boolean>(KEY_PAIR_CHOSEN) == true && from != null && to != null && from != to
        _uiState.update {
            it.copy(
                from = if (chosen && from != null) from else it.from,
                to = if (chosen && to != null) to else it.to,
                pairChosenByUser = chosen,
                amountText = savedState.get<String>(KEY_AMOUNT) ?: "0",
                dashMode = savedState.get<Boolean>(KEY_DASH_MODE) ?: true,
                maxAmount = savedState.get<Long>(KEY_MAX_DUFFS)?.let(::Dash),
                pinnedAmount = savedState.get<Long>(KEY_PINNED_DUFFS)?.let(::Dash)
            )
        }
    }

    /** The mode's rules on the editable form: the pair ([reconcilePair]) and an open sheet. */
    private fun applyModeToForm() {
        reconcilePair()
        dismissConfirmNotInMode()
    }

    /**
     * An open confirm sheet for a pair the mode no longer offers (Advanced mode switched off)
     * closes, as [onDismissConfirm]. Confirm would refuse it anyway ([InternalTransferUIState.support]);
     * a running transfer is not touched.
     */
    private fun dismissConfirmNotInMode() {
        val state = _uiState.value
        val request = state.confirm?.request ?: return
        if (state.status != ExternalSendStatus.Idle) return
        val advanced = state.advancedMode == true
        if (balanceAllowedInMode(request.from, advanced) && balanceAllowedInMode(request.to, advanced)) return
        onDismissConfirm()
    }

    private fun balanceOrNull(name: String): SendBalance? = SendBalance.entries.firstOrNull { it.name == name }

    /**
     * Until the user changes the pair, follow the default as the flag and identity arrive. A
     * user's (or restored) pair is dropped for the default only on CONFIRMED absence: the user
     * has no identity ([InternalTransferUIState.hasIdentity] false) for an Identity or Identity
     * Shielded pair, or the shielded flag is read as off (false) for a Shielded or Identity
     * Shielded pair. While either is unknown (null:
     * not read yet, or a read error) the pair is kept and Continue stays disabled.
     */
    private fun reconcilePair() {
        val state = _uiState.value
        if (state.pairChosenByUser) {
            val sides = setOf(state.from, state.to)
            val identityGone = sides.any(::needsIdentity) && state.hasIdentity == false
            val shieldedOff = sides.any(::isShieldedBalance) && state.shieldedEnabled == false
            // Read as Basic mode (off, or a failed read): a Platform or Identity side is not offered.
            val notInMode = state.advancedMode == false && sides.any { !balanceAllowedInMode(it, advancedMode = false) }
            if (!identityGone && !shieldedOff && !notInMode) return
            _uiState.update { it.copy(pairChosenByUser = false) }
            savedState[KEY_PAIR_CHOSEN] = false
        }
        setPair(
            defaultInternalTransferPair(
                state.shieldedEnabled == true,
                state.hasIdentity == true,
                advancedMode = state.advancedMode == true
            ),
            byUser = false
        )
    }

    /**
     * The fiat currency is [code] now. When it was another one, that one's rate is dropped, and the
     * text of a Max or pinned amount, which was rendered in it, with it: it shows zero, which cannot
     * continue, until a rate in the new currency renders it again ([onRateChanged]).
     */
    private fun onCurrencyChanged(code: String) {
        val before = _uiState.value
        val changed = before.fiatCode != null && before.fiatCode != code
        val rendered = !before.dashMode && (before.maxAmount != null || before.pinnedAmount != null)
        _uiState.update {
            it.copy(
                fiatCode = code,
                rate = if (changed) null else it.rate,
                amountText = if (changed && rendered) "0" else it.amountText
            )
        }
        if (changed && rendered) saveAmount()
    }

    /**
     * A typed fiat amount stays authoritative (its Dash value follows the rate, as [amount]
     * computes it). A Max or pinned amount is authoritative in Dash: in fiat mode its text is
     * only a rendering, so it is re-rendered at the new rate. A late rate of the currency
     * selected before is no rate.
     */
    private fun onRateChanged(newRate: Fiat?) {
        _uiState.update {
            val rate = newRate?.takeIf { rate -> rate.currencyCode == it.fiatCode }
            val coinAuthoritative = it.maxAmount != null || it.pinnedAmount != null
            if (!it.dashMode && coinAuthoritative && rate != null) {
                it.copy(rate = rate, amountText = displayTextFor(it.amount, dashMode = false, rate = rate))
            } else {
                it.copy(rate = rate)
            }
        }
        saveAmount()
    }

    // ── From / To ────────────────────────────────────────────────────────────

    fun onShowPicker(picker: InternalTransferPicker) {
        if (!_uiState.value.formEditable) return
        _uiState.update { it.copy(picker = picker) }
    }

    fun onDismissPicker() {
        _uiState.update { it.copy(picker = null) }
    }

    /** A pick in the open picker; picking the other side's balance swaps them (AC4). */
    fun onBalancePicked(balance: SendBalance) {
        val state = _uiState.value
        val picker = state.picker ?: return
        if (!state.formEditable) return
        if (balance !in state.balances || !state.pickable(picker, balance)) return
        val pair = when (picker) {
            InternalTransferPicker.FROM -> state.pair.withFrom(balance)
            InternalTransferPicker.TO -> state.pair.withTo(balance)
        }
        setPair(pair, byUser = true)
        _uiState.update { it.copy(picker = null) }
    }

    /** AC3: From and To exchange. */
    fun onSwap() {
        val state = _uiState.value
        if (!state.formEditable) return
        setPair(state.pair.swapped(), byUser = true)
    }

    private fun setPair(pair: InternalTransferPair, byUser: Boolean) {
        val state = _uiState.value
        val fromChanged = state.from != pair.from
        val changed = fromChanged || state.to != pair.to
        // A Max of a shielded balance that went away was all of it, never an amount to move from
        // the default pair's From.
        val maxGone = fromChanged && !byUser && state.isMax && state.isPlanned
        _uiState.update {
            it.copy(
                from = pair.from,
                to = pair.to,
                pairChosenByUser = it.pairChosenByUser || byUser,
                confirmRefused = if (changed) false else it.confirmRefused,
                maxAmount = if (changed) null else it.maxAmount,
                // A dropped Max keeps its exact amount (no longer Max): its text may be rounded fiat.
                pinnedAmount = if (maxGone) null else if (changed && it.isMax) it.amount else it.pinnedAmount,
                amountText = if (maxGone) "0" else it.amountText,
                balance = if (fromChanged) null else it.balance,
                maxSendable = if (changed) null else it.maxSendable,
                coreTopUpRoute = if (changed) null else it.coreTopUpRoute
            )
        }
        savedState[KEY_FROM] = pair.from.name
        savedState[KEY_TO] = pair.to.name
        savedState[KEY_PAIR_CHOSEN] = _uiState.value.pairChosenByUser
        saveAmount()
        if (changed) restartBalance()
    }

    /**
     * Observe the From balance and re-read Max for the pair on every balance change, while the
     * page is visible ([onPageVisible]).
     */
    private fun restartBalance() {
        balanceJob?.cancel()
        balanceJob = null
        if (!pageVisible) return
        val from = _uiState.value.from
        val to = _uiState.value.to
        val generation = ++balanceGeneration
        balanceJob = service.observeBalance(from)
            .onEach { balance ->
                if (generation == balanceGeneration) {
                    balanceRetained = false
                    _uiState.update { it.copy(balance = balance) }
                }
            }
            .transformLatest { balance ->
                if (balance == null) {
                    emit(null)
                    return@transformLatest
                }
                var max = service.maxSendable(from, to)
                emit(max)
                // For a pair whose Max is its bound, an unknown Max blocks Continue, and an
                // unchanged balance never re-reads it (as in the External Send). So a failed
                // read is retried on the balance poll cadence until it is known.
                while (max == null && maxBoundsAmount(from, to)) {
                    delay(ExternalSendServiceImpl.BALANCE_POLL_MS)
                    max = service.maxSendable(from, to)
                    if (max != null) emit(max)
                }
            }
            .onEach { max: Dash? ->
                if (generation == balanceGeneration) {
                    maxRetained = false
                    _uiState.update { it.copy(maxSendable = max) }
                }
            }
            .launchIn(viewModelScope)
        checkCoreTopUpRoute()
    }

    /**
     * Read [InternalTransferUIState.coreTopUpRoute] for a Core → Identity pair (off the main
     * thread, in the service), on each pair change and each time the page shows. A read for an
     * earlier pair is cancelled and its generation no longer matches, so a stale route never
     * lands. The route on show is kept until the new one lands: it was read for this same pair
     * (a pair change clears it, [setPair]).
     */
    private fun checkCoreTopUpRoute() {
        topUpRouteJob?.cancel()
        topUpRouteJob = null
        val generation = ++topUpRouteGeneration
        val state = _uiState.value
        if (state.from != SendBalance.CORE || state.to != SendBalance.IDENTITY) return
        topUpRouteJob = viewModelScope.launch {
            val route = service.coreTopUpRoute()
            if (generation == topUpRouteGeneration) {
                _uiState.update {
                    if (it.from == SendBalance.CORE && it.to == SendBalance.IDENTITY) it.copy(coreTopUpRoute = route) else it
                }
            }
        }
    }

    // ── Amount ───────────────────────────────────────────────────────────────

    fun onKeyInput(key: String) {
        val state = _uiState.value
        if (!state.formEditable) return
        // Editing a Max edits the amount on show, also while its plan is made again.
        val decimals = if (state.dashMode) DASH_DECIMALS else FIAT_DECIMALS
        val text = processAmountKeyInput(state.amountText, key, decimals)
        // A key that changes nothing leaves a Max or pinned amount exactly as it is.
        if (text == state.amountText) return
        _uiState.update { it.copy(amountText = text, maxAmount = null, pinnedAmount = null, confirmRefused = false) }
        saveAmount()
    }

    fun onCurrencySelected(dashMode: Boolean) {
        val state = _uiState.value
        if (state.dashMode == dashMode) return
        if (!dashMode && state.rate == null) return
        val amount = state.amount
        // An amount with no fiat value (a huge one, or an unusable rate) is not shown in fiat.
        if (!dashMode && !amount.isZero && amount.toFiatAt(state.rate) == null) return
        val text = if (amount.isZero) "0" else displayTextFor(amount, dashMode, state.rate)
        _uiState.update {
            it.copy(
                dashMode = dashMode,
                amountText = text,
                pinnedAmount = if (amount.isZero || state.isMax) null else amount,
                confirmRefused = false
            )
        }
        saveAmount()
    }

    /** AC6: Max = the From balance minus the fee, when it is known ([InternalTransferUIState.maxAvailable]). */
    fun onMaxClick() {
        val state = _uiState.value
        val max = state.maxAvailable ?: return
        if (!state.formEditable) return
        _uiState.update {
            it.copy(
                maxAmount = max,
                pinnedAmount = null,
                amountText = displayTextFor(max, it.dashMode, it.rate),
                confirmRefused = false
            )
        }
        saveAmount()
    }

    // ── Confirm and transfer ─────────────────────────────────────────────────

    /**
     * Continue: opens the confirm sheet at once, never waiting. For Core → Identity it also starts
     * a fresh top-up route read ([checkCoreTopUpRoute], not awaited) whose result replaces the
     * cached route when it lands, so a stale UNKNOWN or RESUMES_LOCK is always re-checked. A new
     * lock that lands while the sheet is open makes Confirm ([confirmedRequest], [submit], through
     * [stillValid]) close it back to the form with BelowMinimum. A Confirm before the read lands
     * proceeds; the send-time check in `SdkTransparentTopUp` refuses a sub-minimum new lock.
     */
    fun onContinue() {
        val state = _uiState.value
        if (!state.canContinue) return
        openConfirm(state)
        if (state.from == SendBalance.CORE && state.to == SendBalance.IDENTITY) checkCoreTopUpRoute()
    }

    private fun openConfirm(state: InternalTransferUIState) {
        if (state.isPlanned) {
            openPlannedConfirm(state)
            return
        }
        // The SDK wallet is captured here, without suspending: the transfer is refused unless the
        // same wallet is still bound when it runs. The own destination is resolved by the service.
        val request = InternalTransferRequest(
            state.from,
            state.to,
            state.amount,
            state.isMax,
            service.currentWalletIdOrNull()
        )
        _uiState.update { it.copy(confirm = InternalTransferConfirm(request), picker = null, confirmRefused = false) }
        feeJob?.cancel()
        feeJob = viewModelScope.launch {
            val fee = service.estimateFee(request.from, request.to)
            _uiState.update { current ->
                val confirm = current.confirm
                if (confirm?.request == request) {
                    current.copy(confirm = confirm.copy(fee = fee, feeLoading = false))
                } else {
                    current
                }
            }
        }
    }

    /**
     * The confirm sheet of a transfer out of a shielded balance: the plan on show is captured in the
     * request, with the wallet it was made on, and its amount and fee are the ones shown. The three
     * figures add up: the amount is floored and the fee rounded up to whole duffs.
     */
    private fun openPlannedConfirm(state: InternalTransferUIState) {
        val plan = state.currentPlan as? ShieldedSpendPlan.Planned ?: return
        val request = InternalTransferRequest(
            state.from,
            state.to,
            dashOfCredits(plan.recipientCredits),
            state.isMax,
            plan.walletIdHex,
            plan
        )
        feeJob?.cancel()
        val fee = FeeEstimate(feeDashOf(plan.costCredits), exact = true)
        _uiState.update {
            it.copy(
                confirm = InternalTransferConfirm(request, fee, feeLoading = false),
                picker = null,
                confirmRefused = false
            )
        }
    }

    fun onDismissConfirm() {
        feeJob?.cancel()
        _uiState.update { it.copy(confirm = null) }
        dropRetainedValues()
    }

    /**
     * The confirm sheet closed: a balance or Max still [balanceRetained] / [maxRetained] (read
     * before the page was hidden, not yet re-read) is dropped, so a new Continue or Max waits for
     * the re-read. The typed amount and a chosen Max are kept.
     */
    private fun dropRetainedValues() {
        if (!balanceRetained && !maxRetained) return
        val dropBalance = balanceRetained
        val dropMax = maxRetained
        balanceRetained = false
        maxRetained = false
        _uiState.update {
            it.copy(
                balance = if (dropBalance) null else it.balance,
                maxSendable = if (dropMax) null else it.maxSendable
            )
        }
    }

    /**
     * The request the confirm sheet shows, captured BEFORE authentication; null when none.
     *
     * The CAPTURED request is validated, not the live form (whose fiat amount follows the rate).
     * When it no longer validates the sheet is closed and [InternalTransferUIState.confirmRefused]
     * says why, so Confirm never does nothing silently.
     */
    fun confirmedRequest(): InternalTransferRequest? {
        val request = _uiState.value.confirm?.request ?: return null
        return request.takeIf { stillValid(it) }
    }

    /** Authenticated: run [request], unless it is no longer the request on the confirm sheet. */
    fun submit(request: InternalTransferRequest): Boolean {
        if (_uiState.value.confirm?.request != request) return false
        // The balance may have moved during authentication.
        if (!stillValid(request)) return false
        if (!executor.submit(request)) return false
        _uiState.update { it.copy(confirm = null) }
        dropRetainedValues()
        return true
    }

    /**
     * Whether the captured [request] can still be sent: it is the selected, supported pair, the
     * form is idle, the same SDK wallet is bound, and the From balance is known and covers the
     * captured amount (Max when known, as for Continue; out of a shielded balance, the captured
     * plan's whole debit). Otherwise the confirm sheet is closed with
     * [InternalTransferUIState.confirmRefused] set. A captured amount below the pair's minimum
     * as known now (a Core top-up route that landed after the sheet opened, [coreTopUpMinimumAmount])
     * also closes the sheet, without confirmRefused, so the page shows BelowMinimum instead.
     */
    private fun stillValid(request: InternalTransferRequest): Boolean {
        val state = _uiState.value
        if (!state.formEditable) return false
        // A Max and a typed amount share one bound: every withdrawal to Core withdraws the Core fee on top.
        val limit = state.limit
        val balance = state.balance
        val covered = if (isShieldedBalance(request.from)) {
            // The plan itself, not the live one: the SDK refuses it if it no longer holds.
            balance != null && request.plan != null && request.plan.totalDebitedCredits <= maxCreditsOf(balance)
        } else {
            balance != null && limit != null && !request.amount.isGreaterThan(limit)
        }
        val valid = state.from == request.from &&
            state.to == request.to &&
            state.support == InternalTransferSupport.SUPPORTED &&
            request.amount.isPositive &&
            covered &&
            service.currentWalletIdOrNull().equals(request.expectedWalletIdHex, ignoreCase = true)
        val minimum = minimumSendAmount(request.from, request.to)
            ?: coreTopUpMinimumAmount(request.from, request.to, state.coreTopUpRoute)
        if (valid && minimum != null && request.amount.isLessThan(minimum)) {
            feeJob?.cancel()
            _uiState.update { if (it.confirm?.request == request) it.copy(confirm = null) else it }
            if (_uiState.value.confirm == null) dropRetainedValues()
            return false
        }
        if (!valid) {
            feeJob?.cancel()
            _uiState.update { if (it.confirm?.request == request) it.copy(confirm = null, confirmRefused = true) else it }
            if (_uiState.value.confirm == null) dropRetainedValues()
            // Made on another wallet, or for more than the balance now holds: planned anew.
            if (request.plan != null) restartPlanning()
        }
        return valid
    }

    /**
     * The user closed the outcome. Not sent → back to the same amount (Max chosen again
     * deliberately; out of a shielded balance a Max stays one and follows its new plan, which is
     * confirmed again); any other outcome clears the amount for a new transfer (the
     * fragment then returns Home; the cleared amount is what a later visit finds).
     */
    fun onResultAcknowledged() {
        val status = _uiState.value.status as? ExternalSendStatus.Done ?: return
        if (status.result is ExternalSendResult.NotSent) {
            _uiState.update {
                if (it.isPlanned) {
                    it
                } else {
                    it.copy(maxAmount = null, pinnedAmount = if (it.isMax) it.amount else it.pinnedAmount)
                }
            }
        } else {
            _uiState.update { it.copy(amountText = "0", maxAmount = null, pinnedAmount = null) }
        }
        saveAmount()
        executor.acknowledge()
        // The transfer may have built or completed a top-up lock: read the route again.
        if (pageVisible) checkCoreTopUpRoute()
    }

    /**
     * A finished transfer that goes back to the form instead of an outcome: the top-up minimum
     * refusal ([isTopUpMinimumRefusal]) of a request for the pair on show. With another pair
     * selected it is shown as a Not sent outcome, so the user still learns it was not sent.
     */
    private fun returnsToAmount(execution: InternalTransferExecution.Finished): Boolean {
        val state = _uiState.value
        return isTopUpMinimumRefusal(execution.result) &&
            state.from == execution.request.from && state.to == execution.request.to
    }

    /**
     * The transfer of the pair on show was refused as a new top-up lock below the minimum
     * ([isTopUpMinimumRefusal]): nothing was sent. Back to the form, as a Not sent outcome
     * acknowledged (Max dropped, its amount kept), with the route a new lock for the pair on show
     * ([returnsToAmount]), so the form shows BelowMinimum and Continue stays blocked. No outcome
     * screen, and no route re-read now (a read in flight is dropped): the transfer just
     * established the new lock.
     */
    private fun onTopUpMinimumRefused() {
        topUpRouteJob?.cancel()
        topUpRouteJob = null
        ++topUpRouteGeneration
        feeJob?.cancel()
        _uiState.update {
            it.copy(
                confirm = null,
                confirmRefused = false,
                coreTopUpRoute = CoreTopUpRoute.NEW_LOCK,
                maxAmount = null,
                pinnedAmount = if (it.isMax) it.amount else it.pinnedAmount
            )
        }
        saveAmount()
        dropRetainedValues()
        executor.acknowledge()
    }

    /** Close on the sending overlay: the transfer continues on the app scope. */
    fun onHideSending() {
        if (_uiState.value.status is ExternalSendStatus.Sending) _uiState.update { it.copy(sendingHidden = true) }
    }

    /**
     * The lock screen came up. The picker, the confirm sheet and the sending overlay are drawn in
     * the page, which the lock screen covers: they stay as they are and show again after the
     * unlock (an authentication in progress is cancelled by the lock itself and transfers
     * nothing). The outcome overlay is drawn in the page too, and is also withheld, not
     * acknowledged, until [onLockScreenDismissed].
     */
    fun onLockScreen() {
        _uiState.update { it.copy(lockScreenShown = true) }
    }

    /** The wallet is unlocked: an outcome withheld by [onLockScreen] shows. */
    fun onLockScreenDismissed() {
        if (_uiState.value.lockScreenShown) _uiState.update { it.copy(lockScreenShown = false) }
    }

    /** Back closes an open sheet; false when there is nothing to close. */
    fun onBack(): Boolean {
        val state = _uiState.value
        return when {
            state.confirm != null && state.status == ExternalSendStatus.Idle -> {
                onDismissConfirm()
                true
            }
            state.picker != null -> {
                onDismissPicker()
                true
            }
            else -> false
        }
    }

    private fun displayTextFor(amount: Dash, dashMode: Boolean, rate: Fiat?): String =
        if (dashMode) amount.toKeypadString() else amount.toFiatAt(rate)?.toKeypadStringTwoDecimals() ?: "0"

    private fun saveAmount() {
        val state = _uiState.value
        savedState[KEY_AMOUNT] = state.amountText
        savedState[KEY_DASH_MODE] = state.dashMode
        savedState[KEY_MAX_DUFFS] = state.maxAmount?.duffs
        savedState[KEY_PINNED_DUFFS] = state.pinnedAmount?.duffs
    }
}
