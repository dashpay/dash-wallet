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

package de.schildbach.wallet.ui.payments.username

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.IdentityShieldedBalance
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.ShieldedBalanceService
import de.schildbach.wallet.service.platform.sdk.ShieldedPaySource
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendAmount
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlan
import de.schildbach.wallet.service.platform.sdk.ShieldedSpendPlanner
import de.schildbach.wallet.service.platform.sdk.ShieldedTipNotSentReason
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendRequest
import de.schildbach.wallet.service.platform.sdk.ShieldedTipSendResult
import de.schildbach.wallet.service.platform.sdk.ContactTipReview
import de.schildbach.wallet.service.platform.sdk.boundedSdkPlatformQuery
import de.schildbach.wallet.service.platform.sdk.dashToCredits
import de.schildbach.wallet.service.platform.sdk.shieldedBalanceSettled
import de.schildbach.wallet.ui.payments.contact.ContactPayChoiceViewModel
import de.schildbach.wallet.ui.payments.contact.reviewMatchesRecipient
import de.schildbach.wallet.ui.shielded.fiatTextToDashOrNull
import de.schildbach.wallet.ui.shielded.parseDashOrNull
import de.schildbach.wallet.ui.shielded.parseDecimalOrNull
import de.schildbach.wallet.ui.shielded.toDashAt
import de.schildbach.wallet.ui.shielded.toFiatAt
import de.schildbach.wallet.ui.shielded.toKeypadString
import de.schildbach.wallet.ui.shielded.toKeypadStringTwoDecimals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.data.entity.usableRateOrNull
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.ui.enter_amount.processAmountKeyInput
import org.dash.wallet.common.util.readRetryDelayMs
import org.dash.wallet.common.util.retryReadErrors
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeoutException
import javax.inject.Inject

/** What the username payment's amount screen reads. Each flow never throws for an unreadable value: it emits unknown. */
interface UsernamePayAmountReads {
    /** The Shielded balance (account 0); null while unknown. */
    fun observeShieldedBalance(): Flow<Dash?>

    /** The Identity Shielded balance of the user's identity; unknown while a shielded spend settles. */
    fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance>

    /** Whether the user has a username; null while it cannot be read. */
    fun observeHasUsername(): Flow<Boolean?>

    /**
     * A fresh tip review of [username] from [source], the source the payment is paid from
     * ([ShieldedBalanceService.reviewShieldedTip]), with the contact's identity id
     * [contactIdBase58] for a contact: null when the shielded runtime is not ready (never
     * brought up for it) or [source] has no account to review from. Throws the SDK's refusal,
     * and [java.util.concurrent.TimeoutException] when no answer came in time.
     */
    suspend fun reviewRecipient(
        source: ShieldedPaySource,
        username: String,
        contactIdBase58: String?
    ): ContactTipReview?
}

class UsernamePayAmountRepository @Inject constructor(
    private val externalSendService: ExternalSendService,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val identityConfig: BlockchainIdentityConfig
) : UsernamePayAmountReads {
    // Known only while the pool is READY and not stale after a spend; never throws.
    override fun observeShieldedBalance(): Flow<Dash?> = externalSendService.observeBalance(SendBalance.SHIELDED)

    // Observed anew each time the balance settles: the account is read again after a spend, so
    // the amount read before it is never offered.
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance> =
        combine(
            shieldedBalanceService.shieldedSyncStatus,
            shieldedBalanceService.shieldedSpendReconciling,
            ::shieldedBalanceSettled
        ).distinctUntilChanged()
            .flatMapLatest { settled ->
                if (settled) {
                    shieldedBalanceService.observeIdentityShieldedBalance()
                } else {
                    flowOf(IdentityShieldedBalance.Unknown)
                }
            }
            // A failed read is unknown while it is retried, never "no identity account".
            .retryReadErrors(IdentityShieldedBalance.Unknown) { e, attempt ->
                log.warn("identity shielded balance read failed (attempt {}): {}", attempt, e.javaClass.simpleName)
            }

    override fun observeHasUsername(): Flow<Boolean?> =
        identityConfig.observePreservingErrors()
            .map<_, Boolean?> { it.hasUsername }
            // A failed read is unknown (null) while it is retried, never "no username".
            .retryReadErrors(null) { e, attempt ->
                log.warn("identity read failed (attempt {}): {}", attempt, e.javaClass.simpleName)
            }
            .distinctUntilChanged()

    // The review ends in a blocking native call that cancellation cannot interrupt, so it runs
    // outside the caller's job: the caller stops waiting at the deadline, and the abandoned call
    // only reads.
    override suspend fun reviewRecipient(
        source: ShieldedPaySource,
        username: String,
        contactIdBase58: String?
    ): ContactTipReview? {
        val answer = boundedSdkPlatformQuery("usernamePay.reviewShieldedTip", REVIEW_DEADLINE_MS) {
            shieldedBalanceService.reviewShieldedTip(source, username, contactIdBase58)
        } ?: throw TimeoutException("tip review did not answer within ${REVIEW_DEADLINE_MS}ms")
        return answer.orElse(null)
    }

    companion object {
        private val log = LoggerFactory.getLogger(UsernamePayAmountRepository::class.java)

        /** As the pay choice's review ([ContactPayChoiceViewModel.READ_DEADLINE_MS]). */
        private const val REVIEW_DEADLINE_MS = ContactPayChoiceViewModel.READ_DEADLINE_MS
    }
}

/**
 * @property identityShieldedBalance null when the user has no identity account (then only
 *   Shielded is offered).
 * @property amountPlan the plan of the typed amount, [maxPlan] that of Max ([ShieldedSpendAmount.SweepAll]);
 *   each is used only while its [PlanKey] is the current one ([currentAmountPlan], [currentMaxPlan]).
 */
data class UsernamePayAmountUIState(
    val recipient: ShieldedPayRecipient? = null,
    val hasUsername: Boolean? = null,
    val source: ShieldedPaySource = DEFAULT_USERNAME_PAY_SOURCE,
    val shieldedBalance: SourceBalance = SourceBalance.Loading,
    val identityShieldedBalance: SourceBalance? = SourceBalance.Loading,
    val amountText: String = "0",
    val dashMode: Boolean = true,
    val isMax: Boolean = false,
    /** The exact amount while the currency shown is switched, so switching never changes what is sent. */
    val pinnedAmount: Dash? = null,
    val fiatCode: String? = null,
    val rate: Fiat? = null,
    /** The Autohide Balance setting; null until read, true when it cannot be read (masked). */
    val autoHideBalance: Boolean? = null,
    val showSourceSheet: Boolean = false,
    val amountPlan: PlanReading? = null,
    val maxPlan: PlanReading? = null,
    /** Bumped to plan Max again after its plan failed ([UsernamePayAmountViewModel.onMaxClick]). */
    val maxAttempt: Int = 0,
    /** Bumped to plan the typed amount again after its confirmed plan stopped holding (`ShieldedPlanChanged`). */
    val amountAttempt: Int = 0,
    /** The confirm sheet (MO-1247), over this screen; null while closed. */
    val confirm: UsernamePayConfirm? = null,
    /** The send the [UsernamePayExecutor] runs, mirrored. */
    val status: UsernamePayStatus = UsernamePayStatus.Idle,
    /** The user closed a terminal outcome (sent, or may have gone through): the screen leaves. */
    val finished: Boolean = false
) {
    /**
     * The SDK's confirmed Sent outcome, shown by the transaction result screen a Core payment
     * ends on (the fragment opens it once, then acknowledges) instead of the in-screen result
     * (MO-1248). It can be another recipient's payment ([otherRecipientUsername]): it carries the
     * recipient of the payment itself, never this screen's. Null for every other outcome ("may
     * have gone through" included: never success) and once acknowledged.
     */
    val openSuccess: ShieldedPaymentSuccess?
        get() = if (finished) null else usernamePaySuccessOf(status)

    /**
     * The sources the picker lists ([usernamePaySources]), and the selected one while it is only
     * not known to be offered (the username read failing, or not read yet after a restore): an
     * unknown is never "no username", so the selection is kept, and blocked ([balanceOf]).
     */
    val sources: List<ShieldedPaySource>
        get() = usernamePaySources(hasUsername, identityShieldedBalance != null).let { offered ->
            if (source in offered) offered else ShieldedPaySource.entries.filter { it in offered || it == source }
        }

    /** Identity Shielded's balance is unavailable while the username is not known to exist. */
    fun balanceOf(source: ShieldedPaySource): SourceBalance = when (source) {
        ShieldedPaySource.SHIELDED -> shieldedBalance
        ShieldedPaySource.IDENTITY_SHIELDED -> when (hasUsername) {
            true -> identityShieldedBalance ?: SourceBalance.Unavailable
            false -> SourceBalance.Unavailable
            null -> if (identityShieldedBalance == SourceBalance.Loading) SourceBalance.Loading else SourceBalance.Unavailable
        }
    }

    val balance: SourceBalance
        get() = balanceOf(source)

    private val knownBalance: Dash?
        get() = (balance as? SourceBalance.Known)?.balance

    val recipientLabel: RecipientLabel?
        get() = recipient?.let { recipientLabelOf(it.displayName, it.username) }

    /**
     * The username the payment of [status] was sent to, when that is another identity than this
     * screen's [recipient]: the executor runs one payment for the whole app, so this screen can
     * show one that another recipient's screen started. Null for this recipient's own payment,
     * and for a previous process's (not known whose).
     */
    val otherRecipientUsername: String?
        get() {
            val request = usernamePayRequestOf(status) ?: return null
            val own = recipient != null && reviewMatchesRecipient(request.review, recipient.identityId)
            return if (own) null else usernameForDisplay(request.username)
        }

    /** What Max is planned for now: null while the balance is not known. */
    val maxPlanKey: PlanKey?
        get() = knownBalance?.let { PlanKey(source, ShieldedSpendAmount.SweepAll, it, maxAttempt) }

    val currentMaxPlan: ShieldedSpendPlan?
        get() = maxPlan?.takeIf { it.key == maxPlanKey }?.plan

    /** The Max amount: what the current Max plan sends the recipient (several notes: not the balance minus one fee). */
    private val maxAmount: Dash?
        get() = (currentMaxPlan as? ShieldedSpendPlan.Planned)?.let { dashOfCredits(it.recipientCredits) }

    /** The amount in Dash (fiat converted at [rate]); zero when unparseable, without a rate, or a Max not planned. */
    val amount: Dash
        get() = when {
            isMax -> maxAmount ?: Dash.ZERO
            pinnedAmount != null -> pinnedAmount
            dashMode -> parseDashOrNull(amountText) ?: Dash.ZERO
            // An amount no Long holds converts to nothing: zero, Continue disabled, never a crash.
            else -> fiatCode?.let { code -> fiatTextToDashOrNull(amountText, code, rate) } ?: Dash.ZERO
        }

    /** The amount in the other currency, for the amount page; null without a rate. */
    val secondaryAmountText: String?
        get() = if (dashMode) {
            // None without a rate, or for an amount whose fiat value does not fit.
            amount.toFiatAt(rate)?.toKeypadStringTwoDecimals()
        } else {
            amount.toKeypadString()
        }

    /**
     * What the typed amount is planned for now: null for a zero amount, a balance not known, an
     * amount above it (insufficient whatever the fee) and a Max (its plan is [currentMaxPlan]).
     */
    val amountPlanKey: PlanKey?
        get() {
            if (isMax) return null
            val known = knownBalance ?: return null
            val amount = amount
            if (!amount.isPositive || amount.isGreaterThan(known)) return null
            val credits = try {
                dashToCredits(amount)
            } catch (e: ArithmeticException) {
                return null // more credits than a Long holds: never planned
            }
            return PlanKey(source, ShieldedSpendAmount.Exact(credits), known, amountAttempt)
        }

    /** The plan of what Continue would pay: the Max plan for a Max, else the typed amount's. */
    val currentPlan: ShieldedSpendPlan?
        get() = if (isMax) currentMaxPlan else amountPlan?.takeIf { it.key == amountPlanKey }?.plan

    /**
     * Why Continue is disabled. With no amount yet, an unavailable planner is said up front: Max
     * and Continue cannot be used whatever is typed. A Max whose plan failed, found nothing
     * to send or delivers less than a duff has no amount, and says why.
     */
    val problem: UsernamePayProblem?
        get() = if (!amount.isPositive) {
            when (val max = currentMaxPlan) {
                ShieldedSpendPlan.Unavailable -> UsernamePayProblem.FeeUnavailable
                ShieldedSpendPlan.Failed -> if (isMax) UsernamePayProblem.FeeFailed else null
                ShieldedSpendPlan.InsufficientFunds -> if (isMax) UsernamePayProblem.InsufficientFunds else null
                is ShieldedSpendPlan.Planned ->
                    if (isMax) knownBalance?.let { plannedPayProblem(max, it, isMax = true) } else null
                else -> null
            } ?: if (balance == SourceBalance.Unavailable) UsernamePayProblem.BalanceUnavailable else null
        } else {
            usernamePayProblem(amount, balance, currentPlan, isMax, currentMaxPlan)
        }

    /**
     * Max fills in the current Max plan's amount: offered once there is one, and after its plan
     * failed, to plan it again ([UsernamePayAmountViewModel.onMaxClick]).
     */
    val offersMax: Boolean
        get() = currentMaxPlan is ShieldedSpendPlan.Planned || currentMaxPlan == ShieldedSpendPlan.Failed

    /**
     * Continue: a recipient, a positive amount, a plan for exactly it, and nothing against it.
     * In fiat only once the rate is read: until then the fiat number on show (a restored draft's)
     * is not known to be the amount paid. Nor for an amount no fiat value fits (a Max in a very
     * small currency unit): the number on show is not it.
     */
    val canContinue: Boolean
        get() = recipient != null && amount.isPositive && currentPlan is ShieldedSpendPlan.Planned && problem == null &&
            (dashMode || amount.toFiatAt(rate) != null) && confirm == null && status == UsernamePayStatus.Idle && !finished

    /**
     * Whether the amount page offers the DASH/fiat picker. Entering fiat needs a rate
     * ([UsernamePayAmountViewModel.onCurrencySelected]), but going back to DASH never does: a
     * restored fiat draft whose rate is not read yet can always be paid in DASH instead.
     */
    val currencyPickerEnabled: Boolean
        get() = fiatCode != null && (rate != null || !dashMode)

    /** The plan's fee, once planned, for the confirm step (MO-1247). */
    val plannedFee: Dash?
        get() = (currentPlan as? ShieldedSpendPlan.Planned)?.let { feeDashOf(it.feeCredits) }
}

/**
 * The amount and source of a private payment to a username (MO-1246, Figma 7418:54322): the
 * payer picks Shielded or Identity Shielded (Identity Shielded only with a username) and types an
 * amount, and the source's [ShieldedSpendPlanner] decides the exact fee and the Max. Continue
 * needs a plan for exactly the amount, source and balance on show, an amount above the
 * payment's own fee, and a source that covers it and the fee. Whenever the source, the amount
 * or the balance changes, the plan is made again and the old one is dropped ([PlanKey]); a plan
 * being made when its key changes is cancelled. While there is nothing to plan from
 * ([ShieldedSpendPlan.Unavailable]) the same key is planned again until there is.
 *
 * Continue opens the confirm sheet (MO-1247) on exactly the current plan, and reviews the
 * recipient afresh there ([onContinue]); Confirm is enabled only once that review says the
 * recipient is payable. The fragment then asks for the PIN/biometric and hands the captured
 * request ([confirmedRequest]) to the app-scoped [UsernamePayExecutor] ([submit]), whose state
 * this screen mirrors ([UsernamePayAmountUIState.status]). A plan that stopped holding brings
 * the user back here to plan again ([onResultAcknowledged]); nothing is ever resent by itself.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UsernamePayAmountViewModel internal constructor(
    private val reads: UsernamePayAmountReads,
    private val planner: ShieldedSpendPlanner,
    walletUIConfig: WalletUIConfig,
    exchangeRates: ExchangeRatesProvider,
    private val savedState: SavedStateHandle,
    private val executor: UsernamePayExecutor
) : ViewModel() {

    @Inject
    constructor(
        repository: UsernamePayAmountRepository,
        planner: ShieldedSpendPlanner,
        walletUIConfig: WalletUIConfig,
        exchangeRates: ExchangeRatesProvider,
        savedState: SavedStateHandle,
        executor: UsernamePayExecutor
    ) : this(repository as UsernamePayAmountReads, planner, walletUIConfig, exchangeRates, savedState, executor)

    companion object {
        private const val DASH_DECIMALS = 8
        private const val FIAT_DECIMALS = 2

        // The draft, kept across process death as the External Send keeps its amount
        // (`saveAmount` / `restoreOrSeed`). Balances and plans are read again, never saved.
        internal const val KEY_AMOUNT = "username_pay_amount"
        internal const val KEY_DASH_MODE = "username_pay_dash_mode"
        internal const val KEY_PINNED_DUFFS = "username_pay_pinned_duffs"
        internal const val KEY_MAX = "username_pay_max"
        internal const val KEY_SOURCE = "username_pay_source"
        internal const val KEY_FIAT_CODE = "username_pay_fiat_code"

        /**
         * The draft [savedState] holds, on [base] (the recipient); [base] itself when there is
         * none. A fiat draft comes back with the currency its number is in ([KEY_FIAT_CODE]), so
         * the number is never shown as Dash while the rate is read again; without one it comes
         * back in Dash: its exact amount when that was pinned or a Max, else nothing.
         */
        internal fun restoredState(base: UsernamePayAmountUIState, savedState: SavedStateHandle): UsernamePayAmountUIState {
            val amountText = savedState.get<String>(KEY_AMOUNT) ?: return base
            val source = savedState.get<String>(KEY_SOURCE)
                ?.let { name -> ShieldedPaySource.entries.firstOrNull { it.name == name } }
                ?: DEFAULT_USERNAME_PAY_SOURCE
            val dashMode = savedState.get<Boolean>(KEY_DASH_MODE) ?: true
            val fiatCode = savedState.get<String>(KEY_FIAT_CODE)?.takeIf { it.isNotBlank() }
            val pinnedAmount = savedState.get<Long>(KEY_PINNED_DUFFS)?.takeIf { it > 0 }?.let { Dash(it) }
            val isMax = savedState.get<Boolean>(KEY_MAX) == true
            val restored = base.copy(
                amountText = amountText,
                dashMode = dashMode,
                pinnedAmount = pinnedAmount,
                isMax = isMax,
                source = source,
                fiatCode = if (dashMode) null else fiatCode
            )
            return if (dashMode || fiatCode != null) {
                restored
            } else {
                // A fiat number with no currency known: shown in Dash, its exact amount if any.
                restored.copy(dashMode = true, amountText = if (isMax) "0" else pinnedAmount?.toKeypadString() ?: "0")
            }
        }

        private val log = LoggerFactory.getLogger(UsernamePayAmountViewModel::class.java)
    }

    private val _uiState = MutableStateFlow(
        restoredState(
            UsernamePayAmountUIState(recipient = ShieldedPayRecipient.fromArgs { savedState.get<String>(it) }),
            savedState
        )
    )
    val uiState: StateFlow<UsernamePayAmountUIState> = _uiState.asStateFlow()

    /**
     * [UsernamePayAmountUIState.openSuccess] as its own flow, for the fragment's
     * resumed-and-unlocked delivery. It may lag [uiState] by a dispatch; [takeSuccess] checks the
     * live state.
     */
    val openSuccess: StateFlow<ShieldedPaymentSuccess?> = _uiState
        .map { it.openSuccess }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The running review of the open confirm sheet. */
    private var reviewJob: Job? = null

    /** Tells one confirm opening from the next. */
    private var confirmGeneration = 0

    init {
        executor.state
            .onEach { execution -> _uiState.update { it.withStatus(usernamePayStatusOf(execution)) } }
            .launchIn(viewModelScope)

        reads.observeShieldedBalance()
            .onEach { balance -> _uiState.update { it.copy(shieldedBalance = shieldedSourceBalanceOf(balance)) } }
            .launchIn(viewModelScope)

        reads.observeIdentityShieldedBalance()
            .onEach { balance ->
                _uiState.update { it.copy(identityShieldedBalance = identitySourceBalanceOf(balance)) }
                keepSourceOffered()
            }
            .launchIn(viewModelScope)

        reads.observeHasUsername()
            .onEach { has ->
                _uiState.update { it.copy(hasUsername = has) }
                keepSourceOffered()
            }
            .launchIn(viewModelScope)

        walletUIConfig.observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE)
            .map { it ?: false }
            // An unreadable setting masks the balance.
            .catch { emit(true) }
            .onEach { hide -> _uiState.update { it.copy(autoHideBalance = hide) } }
            .launchIn(viewModelScope)

        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            // The code is published with the rate of that same currency, never before it: a fiat
            // amount in a new currency is never converted at the old currency's rate.
            .flatMapLatest { code ->
                exchangeRates.observeExchangeRate(code)
                    .map { code to usableRateOrNull(it) }
                    // A failed read is no rate while it is retried: DASH entry goes on without one.
                    .retryReadErrors(code to null) { e, attempt ->
                        log.warn("exchange rate read failed (attempt {}): {}", attempt, e.javaClass.simpleName)
                    }
            }
            .onEach { (code, rate) -> onRateChanged(code, rate) }
            .launchIn(viewModelScope)

        // One plan per key: a new key cancels the plan being made for the old one.
        viewModelScope.launch {
            _uiState.map { it.maxPlanKey }.distinctUntilChanged().collectLatest { key ->
                if (key == null) {
                    _uiState.update { it.copy(maxPlan = null) }
                } else {
                    _uiState.update { it.copy(maxPlan = PlanReading(key, null)) }
                    planUntilAvailable(key) { plan ->
                        _uiState.update { it.copy(maxPlan = PlanReading(key, plan)) }
                        onMaxPlanned()
                    }
                }
            }
        }
        viewModelScope.launch {
            _uiState.map { it.amountPlanKey }.distinctUntilChanged().collectLatest { key ->
                if (key == null) {
                    _uiState.update { it.copy(amountPlan = null) }
                } else {
                    _uiState.update { it.copy(amountPlan = PlanReading(key, null)) }
                    planUntilAvailable(key) { plan ->
                        _uiState.update { it.copy(amountPlan = PlanReading(key, plan)) }
                    }
                }
            }
        }
    }

    /**
     * Plan [key] and [publish] the answer. [ShieldedSpendPlan.Unavailable] is published and asked
     * again ([readRetryDelayMs]) until there is something to plan from: the account can become
     * ready with its balance reading the same, and then no new key asks for it. Its collector
     * cancels it when the key changes.
     */
    private suspend fun planUntilAvailable(key: PlanKey, publish: (ShieldedSpendPlan) -> Unit) {
        var attempt = 0L
        while (true) {
            val plan = plan(key)
            publish(plan)
            if (plan != ShieldedSpendPlan.Unavailable) return
            delay(readRetryDelayMs(attempt++))
        }
    }

    /**
     * This state mirroring [status]. This recipient's own terminal outcome (sent, or may have gone
     * through) that is replaced was acknowledged, here or on another recipient's screen opened
     * over this one: either way it ends this flow, so its paid draft is never offered again.
     */
    private fun UsernamePayAmountUIState.withStatus(status: UsernamePayStatus): UsernamePayAmountUIState {
        val shown = this.status as? UsernamePayStatus.Done
        val ended = shown?.execution is UsernamePayExecution.Finished && status != shown &&
            shown.result !is ShieldedTipSendResult.NotSent && otherRecipientUsername == null
        return copy(status = status, finished = finished || ended)
    }

    private suspend fun plan(key: PlanKey): ShieldedSpendPlan = try {
        planner.plan(key.source, key.amount)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("shielded spend plan failed: {}", e.javaClass.simpleName)
        ShieldedSpendPlan.Failed
    } catch (e: LinkageError) {
        // The SDK's native library could not load (an Error, not an Exception).
        log.warn("shielded spend plan: SDK native library unavailable")
        ShieldedSpendPlan.Failed
    }

    /**
     * As the Internal Transfer: a typed fiat amount stays authoritative (its Dash value follows
     * the rate). A Max or pinned amount is authoritative in Dash: in fiat mode its text is only a
     * rendering, so it is re-rendered at the new rate.
     */
    private fun onRateChanged(code: String, rate: Fiat?) {
        _uiState.update {
            val coinAuthoritative = it.isMax || it.pinnedAmount != null
            if (!it.dashMode && coinAuthoritative && rate != null) {
                val fiat = it.amount.toFiatAt(rate)
                if (fiat == null) {
                    // No fiat value fits this amount at the new rate: it is no amount any more.
                    it.copy(fiatCode = code, rate = rate, amountText = "0", pinnedAmount = null, isMax = false)
                } else {
                    it.copy(fiatCode = code, rate = rate, amountText = fiat.toKeypadStringTwoDecimals())
                }
            } else {
                it.copy(fiatCode = code, rate = rate)
            }
        }
        saveDraft()
    }

    private fun saveDraft() {
        val state = _uiState.value
        savedState[KEY_AMOUNT] = state.amountText
        savedState[KEY_DASH_MODE] = state.dashMode
        savedState[KEY_PINNED_DUFFS] = state.pinnedAmount?.duffs
        savedState[KEY_MAX] = state.isMax
        savedState[KEY_SOURCE] = state.source.name
        // The currency the amount text is in, for a fiat draft ([restoredState]).
        savedState[KEY_FIAT_CODE] = if (state.dashMode) null else state.fiatCode
    }

    /** A Max on show follows its new plan: the amount shown is what the plan sends. */
    private fun onMaxPlanned() {
        _uiState.update { state ->
            if (!state.isMax || state.currentMaxPlan !is ShieldedSpendPlan.Planned) {
                state
            } else {
                state.copy(amountText = displayTextFor(state.amount, state.dashMode, state.rate))
            }
        }
        saveDraft()
    }

    /** A source no longer offered (the username or identity account went away) falls back to the default. */
    private fun keepSourceOffered() {
        _uiState.update { state ->
            // Only a known absence moves the payment: an unknown keeps the selection (blocked meanwhile).
            val gone = state.source == ShieldedPaySource.IDENTITY_SHIELDED &&
                (state.hasUsername == false || state.identityShieldedBalance == null)
            if (!gone) {
                state
            } else {
                state.copy(
                    source = DEFAULT_USERNAME_PAY_SOURCE,
                    isMax = false,
                    // A Max was all of the source that is gone, never an amount to pay from this one.
                    amountText = if (state.isMax) "0" else state.amountText
                )
            }
        }
        saveDraft()
    }

    fun onKeyInput(key: String) {
        val state = _uiState.value
        // Editing a Max edits the amount on show, also while its plan is made again.
        val decimals = if (state.dashMode) DASH_DECIMALS else FIAT_DECIMALS
        val text = processAmountKeyInput(state.amountText, key, decimals)
        // A key that changes nothing leaves a Max or pinned amount exactly as it is.
        if (text == state.amountText) return
        _uiState.update { it.copy(amountText = text, isMax = false, pinnedAmount = null) }
        saveDraft()
    }

    fun onCurrencySelected(dashMode: Boolean) {
        val state = _uiState.value
        if (state.dashMode == dashMode) return
        if (!dashMode && state.rate == null) return
        val amount = state.amount
        // An amount with no fiat value that fits (a huge one) is not shown in fiat.
        if (!dashMode && !amount.isZero && amount.toFiatAt(state.rate) == null) return
        val text = if (amount.isZero) "0" else displayTextFor(amount, dashMode, state.rate)
        _uiState.update {
            it.copy(
                dashMode = dashMode,
                amountText = text,
                // Switching the currency shown never changes what is sent (a Max follows its plan).
                pinnedAmount = if (amount.isZero || state.isMax) null else amount
            )
        }
        saveDraft()
    }

    /**
     * Max: the current Max plan's amount; nothing while there is none
     * ([UsernamePayAmountUIState.offersMax]). After the plan failed it plans Max again, the
     * amount following once the new plan answers ([onMaxPlanned]); a new failure stays shown.
     */
    fun onMaxClick() {
        val state = _uiState.value
        if (!state.offersMax) return
        if (state.currentMaxPlan == ShieldedSpendPlan.Failed) {
            _uiState.update { it.copy(isMax = true, pinnedAmount = null, maxAttempt = it.maxAttempt + 1) }
            _uiState.update { it.copy(amountText = displayTextFor(it.amount, it.dashMode, it.rate)) }
            saveDraft()
            return
        }
        _uiState.update { it.copy(isMax = true, pinnedAmount = null) }
        _uiState.update { it.copy(amountText = displayTextFor(it.amount, it.dashMode, it.rate)) }
        saveDraft()
    }

    fun onShowSourceSheet() {
        _uiState.update { it.copy(showSourceSheet = true) }
    }

    fun onDismissSourceSheet() {
        _uiState.update { it.copy(showSourceSheet = false) }
    }

    /**
     * Pick [source] (when offered); a Max was all of the old source, so it is cleared. Picking
     * the selected source again plans its Max again when that plan failed.
     */
    fun onSourceSelected(source: ShieldedPaySource) {
        _uiState.update { state ->
            if (source !in state.sources) {
                state.copy(showSourceSheet = false)
            } else if (source == state.source) {
                if (state.currentMaxPlan == ShieldedSpendPlan.Failed) {
                    state.copy(showSourceSheet = false, maxAttempt = state.maxAttempt + 1)
                } else {
                    state.copy(showSourceSheet = false)
                }
            } else {
                val amount = state.amount
                state.copy(
                    source = source,
                    showSourceSheet = false,
                    isMax = false,
                    amountText = if (state.isMax) {
                        if (amount.isZero) "0" else displayTextFor(amount, state.dashMode, state.rate)
                    } else {
                        state.amountText
                    },
                    pinnedAmount = if (state.isMax && !amount.isZero) amount else state.pinnedAmount
                )
            }
        }
        saveDraft()
    }

    // ── Confirm (MO-1247) ───────────────────────────────────────────────────

    /**
     * Continue: open the confirm sheet on exactly the current plan (the one whose amount and fee
     * the sheet shows), with the rate shown here, and review the recipient afresh. Confirm stays
     * disabled until the review says the recipient is payable; a review that cannot be made (the
     * runtime is not ready, it failed or timed out) keeps it disabled with the reason. Nothing is
     * reserved or sent by opening or closing the sheet.
     */
    fun onContinue() {
        val state = _uiState.value
        if (!state.canContinue) return
        val recipient = state.recipient ?: return
        val plan = state.currentPlan as? ShieldedSpendPlan.Planned ?: return
        val generation = ++confirmGeneration
        _uiState.update {
            it.copy(
                confirm = UsernamePayConfirm(
                    generation = generation,
                    recipient = recipient,
                    source = state.source,
                    plan = plan,
                    rate = state.rate,
                    fiatCode = state.fiatCode
                )
            )
        }
        reviewJob?.cancel()
        reviewJob = viewModelScope.launch {
            val review = try {
                // From the source this payment is paid from: the SDK reads what is on file for it.
                usernamePayReviewOf(
                    reads.reviewRecipient(state.source, recipient.username, recipient.contactId),
                    recipient,
                    plan,
                    state.source
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("username payment: recipient review refused: {}", e.javaClass.simpleName)
                usernamePayReviewOf(e)
            } catch (e: LinkageError) {
                // The SDK's native library could not load (an Error, not an Exception).
                log.warn("username payment: SDK native library unavailable for the review")
                UsernamePayReview.Blocked(UsernamePayBlockedReason.CHECK_FAILED)
            }
            _uiState.update { state ->
                val confirm = state.confirm
                if (confirm?.generation == generation) state.copy(confirm = confirm.copy(review = review)) else state
            }
        }
    }

    /** Cancel on the sheet (or Back): nothing was reserved or sent. Ignored while a Confirm is being authorized. */
    fun onDismissConfirm() {
        if (_uiState.value.confirm?.authorizing == true) return
        reviewJob?.cancel()
        _uiState.update { it.copy(confirm = null) }
    }

    /**
     * The first Confirm tap: the exact request the sheet shows, captured BEFORE authentication,
     * and the sheet marked authorizing, so a second tap (or one while the PIN is asked) gets null
     * and sends nothing. Null when Confirm is not enabled.
     */
    fun confirmedRequest(): ShieldedTipSendRequest? {
        var request: ShieldedTipSendRequest? = null
        _uiState.update { state ->
            val confirm = state.confirm
            if (confirm == null || !confirm.canConfirm || state.status != UsernamePayStatus.Idle) {
                request = null
                state
            } else {
                request = confirm.requestOrNull()
                if (request == null) state else state.copy(confirm = confirm.copy(authorizing = true))
            }
        }
        return request
    }

    /**
     * Authenticated: send [request]. Refused unless it is still the request of the sheet on
     * show; one attempt, through the app-scoped [executor], which refuses while another send
     * runs or an outcome is unacknowledged. The sheet closes once the send is accepted.
     */
    fun submit(request: ShieldedTipSendRequest): Boolean {
        val confirm = _uiState.value.confirm ?: return false
        if (!confirm.authorizing || !isRequestOf(confirm, request)) return false
        if (!executor.submit(request)) return false
        _uiState.update { state -> if (state.confirm === confirm) state.copy(confirm = null) else state }
        return true
    }

    /**
     * The PIN/biometric for [request] ended (cancelled, failed, or the send was handed over):
     * Confirm can be tapped again on the sheet still showing it. Cancelling sends nothing and
     * reserves nothing.
     */
    fun onAuthorizationEnded(request: ShieldedTipSendRequest) {
        _uiState.update { state ->
            val confirm = state.confirm
            if (confirm != null && confirm.authorizing && isRequestOf(confirm, request)) {
                state.copy(confirm = confirm.copy(authorizing = false))
            } else {
                state
            }
        }
    }

    /**
     * Confirm's authorization of [request] (from [confirmedRequest]): [authenticate] (the
     * PIN/biometric; null = cancelled, failed or dismissed) and, once it answers with a PIN,
     * [submit]. Whatever happens, the sheet is released afterwards ([onAuthorizationEnded]),
     * also when the caller is cancelled. Returns whether the send was accepted.
     */
    suspend fun authorizeAndSubmit(request: ShieldedTipSendRequest, authenticate: suspend () -> String?): Boolean {
        try {
            if (authenticate() == null) return false
            return submit(request)
        } finally {
            onAuthorizationEnded(request)
        }
    }

    private fun isRequestOf(confirm: UsernamePayConfirm, request: ShieldedTipSendRequest): Boolean {
        val review = (confirm.review as? UsernamePayReview.Ready)?.review ?: return false
        return request.plan === confirm.plan && request.review === review && request.source == confirm.source
    }

    /**
     * The user closed the outcome. Not sent: back to the amount, and for a plan that stopped
     * holding the amount (and Max) is planned again, for the user to review the new fee before
     * confirming again; nothing is resent by itself. Sent and "may have gone through" end the
     * flow ([UsernamePayAmountUIState.finished]); neither is ever retried. The outcome of a
     * payment to another recipient ([UsernamePayAmountUIState.otherRecipientUsername]) never ends
     * this one's: closing it goes back to this recipient's draft.
     */
    fun onResultAcknowledged() {
        val state = _uiState.value
        val status = state.status as? UsernamePayStatus.Done ?: return
        val result = status.result
        if (result is ShieldedTipSendResult.NotSent) {
            if (result.reason == ShieldedTipNotSentReason.PLAN_CHANGED) {
                _uiState.update { it.copy(amountAttempt = it.amountAttempt + 1, maxAttempt = it.maxAttempt + 1) }
            }
        } else if (state.otherRecipientUsername == null) {
            _uiState.update { it.copy(finished = true, confirm = null, showSourceSheet = false) }
        }
        executor.acknowledge(status.execution)
    }

    /**
     * Whether [success] is still the outcome to open in the transaction result screen. The
     * caller opens it and then calls [onResultAcknowledged] in the same main-thread turn, which
     * clears it, so it is opened once.
     */
    fun takeSuccess(success: ShieldedPaymentSuccess): Boolean = _uiState.value.openSuccess == success

    private fun displayTextFor(amount: Dash, dashMode: Boolean, rate: Fiat?): String =
        if (dashMode) amount.toKeypadString() else amount.toFiatAt(rate)?.toKeypadStringTwoDecimals() ?: "0"
}
