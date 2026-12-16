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

package de.schildbach.wallet.ui.payments.send

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import de.schildbach.wallet.Constants
import de.schildbach.wallet.data.UsernameSearchResult
import de.schildbach.wallet.service.platform.sdk.CORE_PAYMENT_DUST_LIMIT_DUFFS
import de.schildbach.wallet.service.platform.sdk.CoreTopUpRoute
import de.schildbach.wallet.service.platform.sdk.DestinationParse
import de.schildbach.wallet.service.platform.sdk.ExternalSendResult
import de.schildbach.wallet.service.platform.sdk.ExternalSendService
import de.schildbach.wallet.service.platform.sdk.ExternalSendServiceImpl
import de.schildbach.wallet.service.platform.sdk.FeeEstimate
import de.schildbach.wallet.service.platform.sdk.IdentityResolution
import de.schildbach.wallet.service.platform.sdk.NotSentReason
import de.schildbach.wallet.service.platform.sdk.SendBalance
import de.schildbach.wallet.service.platform.sdk.SendDestination
import de.schildbach.wallet.service.platform.sdk.SendSupport
import de.schildbach.wallet.service.platform.sdk.balanceAllowedInMode
import de.schildbach.wallet.service.platform.sdk.balanceKindOf
import de.schildbach.wallet.service.platform.sdk.defaultSendSource
import de.schildbach.wallet.service.platform.sdk.coreToCoreAmountCeilingDuffs
import de.schildbach.wallet.service.platform.sdk.coreUriUsername
import de.schildbach.wallet.service.platform.sdk.coreTopUpMinimumAmount
import de.schildbach.wallet.service.platform.sdk.detectSendDestination
import de.schildbach.wallet.service.platform.sdk.externalSendSupport
import de.schildbach.wallet.service.platform.sdk.hasShieldedLeg
import de.schildbach.wallet.service.platform.sdk.isLegacyPaymentRequest
import de.schildbach.wallet.service.platform.sdk.maxBoundsAmount
import de.schildbach.wallet.service.platform.sdk.minimumSendAmount
import de.schildbach.wallet.service.platform.sdk.pickerBalances
import de.schildbach.wallet.service.platform.sdk.sendAllFeeReserveDuffs
import de.schildbach.wallet.ui.more.connections.protocol.DashConnectUri
import de.schildbach.wallet.ui.shielded.parseDashOrNull
import de.schildbach.wallet.ui.shielded.parseDecimalOrNull
import de.schildbach.wallet.ui.shielded.toDashAt
import de.schildbach.wallet.ui.shielded.toFiatAt
import de.schildbach.wallet.ui.shielded.toKeypadString
import de.schildbach.wallet.ui.shielded.toKeypadStringTwoDecimals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.dash.wallet.common.data.WalletUIConfig
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.money.Fiat
import org.dash.wallet.common.payments.parsers.AddressNetwork
import org.dash.wallet.common.services.ExchangeRatesProvider
import org.dash.wallet.common.ui.enter_amount.processAmountKeyInput
import org.dash.wallet.common.util.toFiat
import javax.inject.Inject

private fun Char.isHexDigitChar(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/** The two pages of the external send flow. */
enum class ExternalSendStep { ADDRESS, AMOUNT }

/** What the screen shows for the external send the [ExternalSendExecutor] runs. */
sealed class ExternalSendStatus {
    /** Whether a previous process left a send in flight is still being read; nothing can be sent. */
    object Restoring : ExternalSendStatus()

    object Idle : ExternalSendStatus()

    /** In flight; [shieldedLeg] = a ~30 s proof is involved. */
    data class Sending(val shieldedLeg: Boolean) : ExternalSendStatus()

    /**
     * Terminal until acknowledged. [afterRestart]: the app was closed while a send may have
     * been in flight ([result] is then [ExternalSendResult.MayHaveGoneThrough]).
     */
    data class Done(val result: ExternalSendResult, val afterRestart: Boolean = false) : ExternalSendStatus()
}

/**
 * Why the amount page blocks Continue for the amount entered, shown under the amount. Shared by
 * the External Send and the Internal Transfer ([amountEntryProblem]).
 */
sealed class AmountEntryProblem {
    /** The amount is above what the source can pay ("Insufficient funds", as the Send screen). */
    object InsufficientFunds : AmountEntryProblem()

    /** The amount is below the pair's [minimum] ([minimumSendAmount]); the send would refuse it. */
    data class BelowMinimum(val minimum: Dash) : AmountEntryProblem()
}

/**
 * The send-time top-up refusal of a new lock below the minimum
 * ([NotSentReason.BELOW_TOP_UP_MINIMUM]): the first proof that the top-up needs a new lock, so the
 * amount pages take it back to the amount (route [CoreTopUpRoute.NEW_LOCK], BelowMinimum) instead
 * of showing a Not sent outcome. Shared by the External Send and the Internal Transfer.
 */
internal fun isTopUpMinimumRefusal(result: ExternalSendResult): Boolean =
    (result as? ExternalSendResult.NotSent)?.reason == NotSentReason.BELOW_TOP_UP_MINIMUM

/**
 * What to say about [amount]: nothing for a zero (or empty) amount; else [insufficient] first
 * (more than the source holds can never be sent, whatever the minimum), then an amount below
 * [minimum]. Null when neither applies.
 */
internal fun amountEntryProblem(amount: Dash, insufficient: Boolean, minimum: Dash?): AmountEntryProblem? = when {
    !amount.isPositive -> null
    insufficient -> AmountEntryProblem.InsufficientFunds
    minimum != null && amount.isLessThan(minimum) -> AmountEntryProblem.BelowMinimum(minimum)
    else -> null
}

/**
 * Whether a send from [source] to a Core address is a withdrawal (Platform, Identity or Shielded
 * → Core): its confirm step must record the Core fee rule it was computed under
 * ([ExternalSendRequest.withdrawalCoreFee]), and the send refuses unless that is the live one.
 */
internal fun withdrawsToCore(source: SendBalance, toCore: Boolean): Boolean = toCore && source != SendBalance.CORE

/**
 * The Core fee a withdrawal to Core is confirmed under. Whenever the sheet's estimate carries one
 * ([FeeEstimate.withdrawalCoreFee] of [fee]: Shielded, Platform and Identity → Core estimates
 * include it in the fee they show), that value, so the figure shown and the fee the send checks
 * are one value. Without it, a Platform / Identity → Core sheet (whose estimate can be missing,
 * e.g. the withdrawal preflight is unreadable, while the send can still go through) falls back to
 * [readLive], the live version's rule ([ExternalSendService.withdrawalCoreFee]); a Shielded →
 * Core sheet does not, because its recipient and fee figures come from that estimate. Null for
 * every other pair, or while unknown.
 */
internal suspend fun confirmedWithdrawalCoreFee(
    source: SendBalance,
    toCore: Boolean,
    fee: FeeEstimate?,
    readLive: suspend () -> Dash?
): Dash? = when {
    !withdrawsToCore(source, toCore) -> null
    fee?.withdrawalCoreFee != null -> fee.withdrawalCoreFee
    source == SendBalance.SHIELDED -> null
    else -> readLive()
}

/**
 * Whether an unknown Max of a [source] → [destinationKind] pair is re-read on the balance poll
 * cadence while the [balance] stays unchanged (the balance feed is distinct, so nothing else
 * re-reads it): a pair whose Max is its bound ([maxBoundsAmount]), and Core → Core, whose fee
 * reserve can be briefly unreadable ([coreToCoreMaxCanExist]). A Shielded → Core Max does not
 * depend on the protocol version being readable (`shieldedToCoreMaxDuffs` uses the larger
 * minimum then), so its null is a real "no Max" and is not polled. Shared by the External Send
 * and Internal Transfer amount pages.
 */
internal fun retriesUnknownMax(source: SendBalance, destinationKind: SendBalance, balance: Dash): Boolean =
    maxBoundsAmount(source, destinationKind) ||
        (isCoreToCore(source, destinationKind) && coreToCoreMaxCanExist(balance))

/**
 * Whether a withdrawal to Core ([withdrawsToCore]) was confirmed under protocol 13, i.e. with a
 * Core fee of zero ([confirmedCoreFee]): Drive converts a queued withdrawal (for example one held
 * by the daily withdrawal limit) under the protocol in force at conversion time, so if 14
 * activates first, DPP carves the asset unlock's Core fee out and the recipient receives up to
 * that fee less. The confirm sheets then mark the recipient amount approximate and say why.
 */
internal fun payoutMayDropAtUpgrade(source: SendBalance, toCore: Boolean, confirmedCoreFee: Dash?): Boolean =
    withdrawsToCore(source, toCore) && confirmedCoreFee?.duffs == 0L

/**
 * Whether an unknown Max of a [source] → [destinationKind] pair may only be waiting for the
 * protocol version: a Shielded → Core Max is unknown while the version (or the SDK's Core fee
 * rate) cannot be read ([readWithdrawalCoreFee], [ExternalSendService.withdrawalCoreFee] null).
 * True only then, so a null Max for a known version (a balance too small to withdraw) is never
 * polled. Shared by the External Send and Internal Transfer amount pages.
 */
internal suspend fun maxAwaitsProtocolVersion(
    source: SendBalance,
    destinationKind: SendBalance,
    readWithdrawalCoreFee: suspend () -> Dash?
): Boolean = source == SendBalance.SHIELDED && destinationKind == SendBalance.CORE && readWithdrawalCoreFee() == null

/**
 * Re-reads an unknown Max of a [source] → [destinationKind] pair after its first read
 * ([initialMax]), emitting each known one through [emitMax]: on the [retryDelayMs] cadence while
 * [retry] ([retriesUnknownMax]) or while the protocol version cannot be read
 * ([maxAwaitsProtocolVersion]). When the version probe succeeds after a null Max, that Max may
 * have failed only on the version read the probe now passes, and an unchanged balance never
 * re-reads it: it is read once more at once, and a null then is a real "none". Shared by the
 * External Send and Internal Transfer amount pages.
 */
internal suspend fun retryUnknownMax(
    initialMax: Dash?,
    retry: Boolean,
    source: SendBalance,
    destinationKind: SendBalance,
    retryDelayMs: Long,
    readWithdrawalCoreFee: suspend () -> Dash?,
    readMax: suspend () -> Dash?,
    emitMax: suspend (Dash) -> Unit
) {
    var max = initialMax
    while (max == null) {
        if (!retry) {
            var feeKnown = false
            val awaits = maxAwaitsProtocolVersion(source, destinationKind) {
                readWithdrawalCoreFee().also { feeKnown = it != null }
            }
            if (!awaits) {
                if (feeKnown) readMax()?.let { emitMax(it) }
                return
            }
        }
        delay(retryDelayMs)
        max = readMax()
        if (max != null) emitMax(max)
    }
}

/**
 * The mode External Send follows: Basic for the quick send ([ExternalSendViewModel.ARG_QUICK_SEND]),
 * as Quick Receive's tabs are (`ReceiveViewModel.tabModeFor`), else the [setting].
 */
internal fun quickSendMode(quickSend: Boolean, setting: Flow<Boolean>): Flow<Boolean> =
    if (quickSend) flowOf(false) else setting

/** A Core → Core pair. */
internal fun isCoreToCore(source: SendBalance, destinationKind: SendBalance): Boolean =
    source == SendBalance.CORE && destinationKind == SendBalance.CORE

/**
 * Whether a Core → Core Max could exist for the pooled [balance]: its fee reserve is at least
 * that of one coin with change ([sendAllFeeReserveDuffs] of one coin) and it must leave the
 * recipient at least [CORE_PAYMENT_DUST_LIMIT_DUFFS]. Below that an unknown Max is not
 * re-read: a new balance re-reads it anyway.
 */
internal fun coreToCoreMaxCanExist(balance: Dash): Boolean =
    balance.duffs >= sendAllFeeReserveDuffs(1) + CORE_PAYMENT_DUST_LIMIT_DUFFS

/**
 * The confirm sheet: [request] is exactly what Confirm sends. [fee] null with [feeLoading] false
 * means the fee cannot be known before the send (never fabricated).
 */
data class ExternalSendConfirm(
    val request: ExternalSendRequest,
    val fee: FeeEstimate? = null,
    val feeLoading: Boolean = true
) {
    /**
     * A Core → Core Max: the fee comes OUT of [ExternalSendRequest.amount] (delivered =
     * amount − fee, total = amount). The send pays the recipient exactly that delivered figure
     * ([ExternalSendRequest.coreMaxFee]); the fee is a reserve, and its unused part returns to
     * the wallet as change (or goes to the fee when it would be dust).
     */
    val feeIncluded: Boolean
        get() = request.isMax && request.source == SendBalance.CORE && request.destination is SendDestination.Core

    /**
     * A withdrawal to Core confirmed under protocol 13: the recipient amount is approximate
     * ([payoutMayDropAtUpgrade]).
     */
    val payoutMayDropAtUpgrade: Boolean
        get() = payoutMayDropAtUpgrade(request.source, request.destination is SendDestination.Core, request.withdrawalCoreFee)

    /**
     * What the recipient receives: the amount; for a Core → Core Max the amount minus the fee
     * (null while the fee is loading or unknown: the gross amount would overstate it). Every
     * withdrawal to Core, a Shielded → Core Max included, withdraws the asset unlock's Core fee
     * (of the confirmed protocol version) on top of the amount
     * (`ExternalSendServiceImpl.sendFromShielded`), so its recipient receives the amount and the
     * fee carries the Core fee.
     */
    val recipientAmount: Dash?
        get() = if (feeIncluded) fee?.let { request.amount - it.fee } else request.amount

    /**
     * What leaves the balance: what the recipient receives plus the fee (null while the fee is
     * unknown), or for a Core → Core Max the amount (at most: the fee is a reserve).
     */
    val total: Dash?
        get() = if (feeIncluded) request.amount else recipientAmount?.let { amount -> fee?.let { amount + it.fee } }

    /**
     * Whether Confirm may capture [request]. A Core → Core Max pays exactly the recipient figure,
     * so it needs its fee ([ExternalSendRequest.coreMaxFee]) and a recipient amount of at least
     * [CORE_PAYMENT_DUST_LIMIT_DUFFS]: without them the send refuses it, and the user would have
     * authenticated for nothing. A withdrawal to Core ([withdrawsToCore]) needs the Core fee rule
     * it was confirmed under ([ExternalSendRequest.withdrawalCoreFee]), which the send requires.
     * Every other request can be confirmed while its fee is unknown.
     */
    val canConfirm: Boolean
        get() = (
            !feeIncluded ||
                (request.coreMaxFee != null && (recipientAmount?.duffs ?: 0L) >= CORE_PAYMENT_DUST_LIMIT_DUFFS)
            ) &&
            (!withdrawsToCore(request.source, request.destination is SendDestination.Core) || request.withdrawalCoreFee != null)
}

/**
 * Single UI state of the external send (MO-1121).
 *
 * @property balance the selected [source]'s spendable balance; null = unknown (shown as a
 *   placeholder, never as 0, and it blocks Continue).
 * @property maxSendable null = unknown: Max is unavailable and the [balance] bounds the amount.
 * @property maxPending Max was set when the source changed: it follows the new [source] once
 *   that source's [maxSendable] is known (or is dropped when it has none). Meanwhile the amount
 *   is zero, so the old source's Max can never be confirmed against the new source.
 * @property pinnedAmount the exact amount while [amountText] is only its rendering (a currency
 *   switch rounds fiat to two decimals, a dropped Max leaves its text): never re-parsed until
 *   the user edits the amount (see `ShieldedTransferViewModel`'s pinnedAmount).
 * @property identityResolution for an identity destination: null while checking.
 * @property coreTopUpRoute for an identity destination, what a Core top-up of it would do now
 *   ([ExternalSendService.coreTopUpRoute]): a new lock is held to the top-up minimum
 *   ([coreTopUpMinimumAmount]). Null until read (treated as unknown: no minimum, the send decides);
 *   read for the current destination only.
 * @property sourceChosenByUser the user picked [source] in the sheet; until then the source is
 *   chosen automatically as the inputs arrive ([defaultSendSource]: the destination's own kind
 *   once [destinationKindBalance] is known to be funded).
 * @property destinationKindBalance the last known balance of the destination's own kind (the
 *   Shielded balance for a Shielded address, …), for the default source; null until read. Kept
 *   when a read is unknown, so the default does not flip back while a source switch re-reads it.
 * @property advancedMode the Settings "Advanced mode" switch; null until first read. Off (or
 *   unread) is Basic mode: no Platform or Identity source, and no Platform address or identity
 *   destination ([balanceAllowedInMode]). The flow starts (prefill, process restore) only once
 *   it is read.
 * @property finished the user acknowledged a terminal outcome other than not-sent: the flow is
 *   over and the form, which still holds the sent amount, stays inert while the screen leaves
 *   (the executor returning to Idle must not re-enable it).
 */
data class ExternalSendUIState(
    val step: ExternalSendStep = ExternalSendStep.ADDRESS,
    val addressInput: String = "",
    val addressParse: DestinationParse = DestinationParse.Empty,
    /**
     * [addressInput] is a payment request the older Send screen owns ([isLegacyPaymentRequest]:
     * an invoice link, a contact's or Bluetooth `dash:` URI): Continue opens it there.
     */
    val addressIsPaymentRequest: Boolean = false,
    /**
     * [addressInput] is a DashConnect link (where DashConnect is enabled): Continue opens
     * Connections, which validates and approves it, as the older Send address screen did.
     */
    val addressIsConnectLink: Boolean = false,
    /**
     * The DashPay username the Core link being paid names ([coreUriUsername]), or null. While
     * it is set, [payee] says who is paid: until it is known nothing can be confirmed.
     */
    val payeeUsername: String? = null,
    /** What [payeeUsername] (or [contactUserId]) resolved to ([ContactPayeeResolver]); null while it is looked up. */
    val payee: PayeeLookup? = null,
    /** A contact chosen to be paid ([ExternalSendViewModel.ARG_CONTACT_USER_ID]), or null. */
    val contactUserId: String? = null,
    /**
     * The Autohide Balance setting ([WalletUIConfig.AUTO_HIDE_BALANCE]): whether the From card
     * opens with the balance masked. Null until read, and true when it cannot be read: masked.
     */
    val autoHideBalance: Boolean? = null,
    val clipboardShown: Boolean = false,
    val clipboardEntries: List<String> = emptyList(),
    val destination: SendDestination? = null,
    val amountText: String = "0",
    val dashMode: Boolean = true,
    val maxAmount: Dash? = null,
    val maxPending: Boolean = false,
    val pinnedAmount: Dash? = null,
    val fiatCode: String? = null,
    val rate: Fiat? = null,
    val source: SendBalance = SendBalance.CORE,
    val sourceChosenByUser: Boolean = false,
    val destinationKindBalance: Dash? = null,
    val advancedMode: Boolean? = null,
    val hasIdentity: Boolean? = null,
    val destinationIsOwnIdentity: Boolean? = null,
    val identityResolution: IdentityResolution? = null,
    val coreTopUpRoute: CoreTopUpRoute? = null,
    val balance: Dash? = null,
    val maxSendable: Dash? = null,
    val showSourceSheet: Boolean = false,
    val confirm: ExternalSendConfirm? = null,
    val status: ExternalSendStatus = ExternalSendStatus.Idle,
    val finished: Boolean = false,
    val quickSend: Boolean = false,
    val balanceRevealed: Boolean = false
) {
    /**
     * The quick send ([ExternalSendViewModel.ARG_QUICK_SEND]), opened while the wallet may be
     * locked, shows nothing of the balances until the user authenticates
     * ([ExternalSendViewModel.onBalanceRevealed]), as the older Send screen did there: the From
     * card's balance is masked, Max asks for the PIN first and "Insufficient funds" is not said.
     * Nothing else on the amount page depends on the funds either: Continue does not check
     * them ([canContinueAmount]), the default source is the destination's own kind whatever
     * it holds ([ExternalSendViewModel.autoPickSource]) and a process restore brings back no
     * amount. The funds are checked after the confirm's authentication
     * ([ExternalSendViewModel.coversConfirmedAmount]), which counts as the reveal. The
     * fragment also asks for the PIN before closing or opening an outcome (an earlier send's
     * warning after a restart included).
     */
    val balanceHidden: Boolean
        get() = quickSend && !balanceRevealed

    /** [amountProblem] as shown: while [balanceHidden], only what does not depend on the funds. */
    val shownAmountProblem: AmountEntryProblem?
        get() = if (balanceHidden) amountEntryProblem(amount, insufficient = false, minimumAmount) else amountProblem

    /**
     * The txid of a sent outcome that is shown by the transaction result screen (the fragment
     * opens it once, then acknowledges) instead of the in-screen result. Null for every other
     * outcome, for a Sent without a well-formed txid (64 hex characters, so `Sha256Hash.wrap`
     * cannot throw), and once acknowledged ([finished]).
     */
    val openTransactionResult: String?
        get() = if (finished) {
            null
        } else {
            ((status as? ExternalSendStatus.Done)?.result as? ExternalSendResult.Sent)?.txIdOrNull
                ?.takeIf { txId -> txId.length == 64 && txId.all { it.isHexDigitChar() } }
        }

    /** The form can be edited: no send running or unacknowledged, and the flow not over. */
    val formEditable: Boolean
        get() = status == ExternalSendStatus.Idle && !finished

    /**
     * The mode has been read and the flow started (prefill, process restore): until then the
     * address page takes no input ([ExternalSendViewModel.onAddressChanged]), so the screen
     * disables it and holds a scan result until this is true.
     */
    val acceptsInput: Boolean
        get() = advancedMode != null

    /** Whether this mode sends from or to [balance] ([balanceAllowedInMode]); unread = Basic. */
    fun allowsBalance(balance: SendBalance): Boolean = balanceAllowedInMode(balance, advancedMode == true)

    /**
     * A destination of this network that only Advanced mode sends to (a Platform address or an
     * identity), with Advanced mode read as off: the address page says to turn it on.
     */
    val destinationNeedsAdvancedMode: Boolean
        get() = advancedMode == false &&
            (addressParse as? DestinationParse.Valid)?.destination?.let { !allowsBalance(balanceKindOf(it)) } == true

    /** A non-blank input that is not a destination this mode sends to. */
    val addressError: Boolean
        get() = addressParse is DestinationParse.WrongNetwork ||
            (addressParse is DestinationParse.Invalid && !addressIsPaymentRequest && !addressIsConnectLink) ||
            destinationNeedsAdvancedMode

    val canContinueAddress: Boolean
        get() = advancedMode != null &&
            (
                addressIsPaymentRequest || addressIsConnectLink ||
                    (addressParse as? DestinationParse.Valid)?.destination?.let { allowsBalance(balanceKindOf(it)) } == true
                ) &&
            !finished

    /**
     * The sources the sheet lists, in order; Identity only for a user who has one, and only the
     * balances this mode offers ([pickerBalances]).
     */
    val sources: List<SendBalance>
        get() = pickerBalances(hasIdentity, advancedMode == true).filter {
            // A contact is paid from Core only, as the older Send screen paid them: their
            // contact address is claimed and marked used around a Core send.
            payee !is PayeeLookup.Contact || it == SendBalance.CORE
        }

    /** The contact being paid, at their contact address ([PayeeLookup.Contact]); null otherwise. */
    val contactPayee: PayeeLookup.Contact?
        get() = payee as? PayeeLookup.Contact

    /** The username shown for a contact being paid, instead of an address; null otherwise. */
    val payeeName: String?
        get() = contactPayee?.userData?.dashPayProfile?.username

    /** The payee's profile, for the sheet offered after the payment; null when none was found. */
    val payeeUserData: UsernameSearchResult?
        get() = when (val payee = payee) {
            is PayeeLookup.Contact -> payee.userData
            is PayeeLookup.NotContact -> payee.userData
            else -> null
        }

    /**
     * Nothing can be confirmed: the link names a user who is not resolved yet, or whose lookup
     * failed; or a chosen contact ([contactUserId]) is not resolved to a contact address.
     */
    val payeeBlocks: Boolean
        get() = when {
            contactUserId != null -> payee !is PayeeLookup.Contact
            payeeUsername != null -> payee == null || payee is PayeeLookup.Unavailable
            else -> false
        }

    /** Whether [source] can pay [destination]; null before a destination is set. */
    fun supportOf(source: SendBalance): SendSupport? = destination?.let {
        externalSendSupport(source, it, hasIdentity == true, destinationIsOwnIdentity)
    }

    /**
     * The amount page offers Max: when the service knows the max sendable, and while the quick
     * send hides the balances ([balanceHidden]) always, since whether there is one would tell
     * the funds before the PIN. Max then applies, or does nothing, after it ([onMaxClick]).
     */
    val offersMax: Boolean
        get() = balanceHidden || maxSendable != null

    /** Max is set: the exact [maxAmount], whatever the currency shown. */
    val isMax: Boolean
        get() = maxAmount != null

    /** The amount in Dash (fiat converted at [rate]); zero when unparseable or no rate. */
    val amount: Dash
        get() = maxAmount ?: pinnedAmount ?: if (dashMode) {
            parseDashOrNull(amountText) ?: Dash.ZERO
        } else {
            val code = fiatCode
            if (code == null) Dash.ZERO else parseDecimalOrNull(amountText)?.toFiat(code)?.toDashAt(rate) ?: Dash.ZERO
        }

    /** The amount in the other currency, '.'-separated for the amount page; null without a rate. */
    val secondaryAmountText: String?
        get() = if (dashMode) {
            amount.toFiatAt(rate)?.toKeypadStringTwoDecimals() ?: if (rate == null) null else "0"
        } else {
            amount.toKeypadString()
        }

    /**
     * What the amount may not exceed: the max sendable when known, else the balance; for a
     * pair whose Max is its bound ([maxBoundsAmount]) the max sendable only (null blocks). A
     * typed Core → Core amount pays its fee on top, so it must leave the least fee of a payment
     * out of the pooled balance ([coreToCoreAmountCeilingDuffs]); the SDK would otherwise refuse
     * it for the fee only after the confirm sheet.
     */
    val limit: Dash?
        get() {
            if (source == SendBalance.CORE && destination is SendDestination.Core && !isMax) {
                return coreToCoreAmountCeilingDuffs(balance?.duffs)?.let(::Dash)
            }
            return if (maxIsTheBound) maxSendable else maxSendable ?: balance
        }

    private val maxIsTheBound: Boolean
        get() = destination?.let { maxBoundsAmount(source, balanceKindOf(it)) } == true

    /**
     * The amount is above [limit], or above the known [balance] even while [limit] is unknown
     * (a pair whose Max is its bound, with that Max not read): no pair can send more than the
     * source holds, so that is reported, not only blocked.
     */
    val exceedsBalance: Boolean
        get() = limit?.let { amount.isGreaterThan(it) } == true || balance?.let { amount.isGreaterThan(it) } == true

    /**
     * The least amount the selected pair accepts ([minimumSendAmount]), or for a Core top-up that
     * builds a new lock the top-up minimum ([coreTopUpMinimumAmount]); null without one.
     */
    val minimumAmount: Dash?
        get() = destination?.let {
            val kind = balanceKindOf(it)
            minimumSendAmount(source, kind) ?: coreTopUpMinimumAmount(source, kind, coreTopUpRoute)
        }

    /** Why Continue is blocked for the amount entered, shown under the amount ([amountEntryProblem]). */
    val amountProblem: AmountEntryProblem?
        get() = amountEntryProblem(amount, exceedsBalance, minimumAmount)

    /** An identity destination must be confirmed to exist (AC8); NotFound or Unknown blocks. */
    val identityBlocks: Boolean
        get() = destination is SendDestination.Identity && identityResolution !is IdentityResolution.Found

    val canContinueAmount: Boolean
        get() = step == ExternalSendStep.AMOUNT &&
            destination != null &&
            source in sources &&
            allowsBalance(balanceKindOf(destination)) &&
            supportOf(source) == SendSupport.SUPPORTED &&
            amount.isPositive &&
            !maxPending &&
            balance != null &&
            // While [balanceHidden] the funds are checked after the confirm's authentication.
            (balanceHidden || (limit != null && !exceedsBalance)) &&
            shownAmountProblem == null &&
            (dashMode || rate != null || pinnedAmount != null || maxAmount != null) &&
            !identityBlocks &&
            !payeeBlocks &&
            formEditable
}

/**
 * The external send flow (MO-1121) of the payments screen, in both modes (Basic mode offers
 * fewer balances, see [ExternalSendUIState.advancedMode]): address, then amount and source, then
 * confirm → PIN/biometric (the fragment) → [ExternalSendExecutor]. Nothing optimistic: the send
 * state is mirrored from the executor.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ExternalSendViewModel internal constructor(
    private val service: ExternalSendService,
    private val executor: ExternalSendExecutor,
    walletUIConfig: WalletUIConfig,
    exchangeRates: ExchangeRatesProvider,
    private val savedState: SavedStateHandle,
    private val network: AddressNetwork,
    private val maxRetryDelayMs: Long = ExternalSendServiceImpl.BALANCE_POLL_MS,
    /** A DashConnect link, where the build supports DashConnect ([ExternalSendUIState.addressIsConnectLink]). */
    private val isConnectLink: (String) -> Boolean = { false },
    /** Who a link's DashPay username names ([ExternalSendUIState.payee]). */
    private val contactPayees: ContactPayeeResolver = ContactPayeeResolver { PayeeLookup.NotContact(null) }
) : ViewModel() {

    @Inject
    constructor(
        service: ExternalSendService,
        executor: ExternalSendExecutor,
        walletUIConfig: WalletUIConfig,
        exchangeRates: ExchangeRatesProvider,
        savedState: SavedStateHandle,
        contactPayees: ContactPayeeLookup
    ) : this(
        service,
        executor,
        walletUIConfig,
        exchangeRates,
        savedState,
        AddressNetwork.fromId(Constants.NETWORK_PARAMETERS.id),
        isConnectLink = { Constants.SUPPORTS_CONNECT && DashConnectUri.isConnectUri(it) },
        contactPayees = contactPayees
    )

    companion object {
        /** Nav argument: a scanned/typed destination (address, identity id or `dash:` URI). */
        const val ARG_PREFILL = "prefill"

        /**
         * Nav argument: a contact to pay, by identity id (the profile sheet's Pay). The flow
         * resolves their contact address ([ContactPayeeResolver.lookupUserId]) and opens on the
         * amount step; no address page.
         */
        const val ARG_CONTACT_USER_ID = "contactUserId"

        /**
         * Nav argument (`nav_quick_send`): the quick send, opened while the wallet may be
         * locked. Basic mode's sources whatever the setting (no Platform or identity balance,
         * nor whether an identity exists), and the balances hidden until the user authenticates
         * ([ExternalSendUIState.balanceHidden]).
         */
        const val ARG_QUICK_SEND = "quickSend"

        internal const val KEY_SEEDED = "external_send_seeded"
        internal const val KEY_ADDRESS = "external_send_address"
        internal const val KEY_STEP = "external_send_step"
        internal const val KEY_AMOUNT = "external_send_amount"
        internal const val KEY_DASH_MODE = "external_send_dash_mode"
        internal const val KEY_MAX_DUFFS = "external_send_max_duffs"
        internal const val KEY_MAX_PENDING = "external_send_max_pending"
        internal const val KEY_PINNED_DUFFS = "external_send_pinned_duffs"
        internal const val KEY_SOURCE = "external_send_source"
        internal const val KEY_SOURCE_CHOSEN = "external_send_source_chosen"
        internal const val KEY_OPENED_ON_AMOUNT = "external_send_opened_on_amount"
        internal const val KEY_FINISHED = "external_send_finished"

        private const val DASH_DECIMALS = 8
        private const val FIAT_DECIMALS = 2
        private const val MAX_CLIPBOARD_ENTRIES = 3

        /** Clipboard text read past this is ignored: far more than a few addresses or URIs. */
        internal const val MAX_CLIPBOARD_CHARS = 4096

        /** Whitespace-separated clipboard tokens validated at most, before the entries are taken. */
        internal const val MAX_CLIPBOARD_TOKENS = 64

        private val WHITESPACE = Regex("\\s+")

        /**
         * [text] cut to at most [MAX_CLIPBOARD_CHARS], never through a token: when the cut lands
         * inside a token (the character just past it is not whitespace), that partial last token
         * is dropped. A prefix of a token is never validated: a `dash:` URI cut before its `r=`
         * would read as a plain payment instead of an invoice.
         */
        internal fun boundedClipboardText(text: String): String {
            if (text.length <= MAX_CLIPBOARD_CHARS) return text
            val cut = text.substring(0, MAX_CLIPBOARD_CHARS)
            if (WHITESPACE.matches(text.substring(MAX_CLIPBOARD_CHARS, MAX_CLIPBOARD_CHARS + 1))) return cut
            val lastSeparator = WHITESPACE.findAll(cut).lastOrNull() ?: return ""
            return cut.substring(0, lastSeparator.range.first)
        }

        /** "tdash1z...lrs27eg4" — the first 7 and last 8 characters of a long address or id. */
        fun shorten(value: String, head: Int = 7, tail: Int = 8): String =
            if (value.length <= head + tail + 3) value else "${value.take(head)}...${value.takeLast(tail)}"
    }

    private val _uiState = MutableStateFlow(ExternalSendUIState())
    val uiState: StateFlow<ExternalSendUIState> = _uiState.asStateFlow()

    /**
     * [ExternalSendUIState.openTransactionResult] as its own flow, for the fragment's
     * resumed-and-unlocked delivery. It may lag [uiState] by a dispatch; [takeTransactionResult]
     * checks the live state.
     */
    val openTransactionResult: StateFlow<String?> = _uiState
        .map { it.openTransactionResult }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var balanceJob: Job? = null

    /**
     * The destination's own-kind balance to watch for the default source, while another source
     * is selected (the selected source's own read covers it otherwise); null watches nothing.
     */
    private val ownKindToWatch = MutableStateFlow<SendBalance?>(null)
    private var balanceGeneration = 0
    private var identityJob: Job? = null
    private var ownIdentityJob: Job? = null
    private var topUpRouteJob: Job? = null
    private var feeJob: Job? = null
    private var payeeJob: Job? = null

    init {
        if (savedState.get<Boolean>(KEY_FINISHED) == true) {
            _uiState.update { it.copy(finished = true) }
        }
        // Not saved: a recreated quick send hides the balances again.
        val quickSend = savedState.get<Boolean>(ARG_QUICK_SEND) == true
        _uiState.update { it.copy(quickSend = quickSend) }

        // The prefill and a process restore wait for the first read of the mode, which decides
        // which destinations and sources this flow offers. A failed read emits false (Basic).
        quickSendMode(quickSend, walletUIConfig.observeAdvancedMode())
            .distinctUntilChanged()
            .onEach(::onAdvancedModeChanged)
            .launchIn(viewModelScope)

        service.observeHasIdentity()
            .onEach { has ->
                _uiState.update { it.copy(hasIdentity = has) }
                autoPickSource()
            }
            .launchIn(viewModelScope)

        walletUIConfig.observePreservingErrors(WalletUIConfig.AUTO_HIDE_BALANCE)
            .map { it ?: false }
            // An unreadable setting masks the balance: the safe side for a payment opened in public.
            .catch { emit(true) }
            .onEach { hide -> _uiState.update { it.copy(autoHideBalance = hide) } }
            .launchIn(viewModelScope)

        walletUIConfig.observe(WalletUIConfig.SELECTED_CURRENCY)
            .filterNotNull()
            .onEach { code -> _uiState.update { it.copy(fiatCode = code) } }
            .flatMapLatest(exchangeRates::observeExchangeRate)
            .onEach { rate -> _uiState.update { it.copy(rate = rate?.fiat) } }
            .launchIn(viewModelScope)

        ownKindToWatch
            .flatMapLatest { kind ->
                if (kind == null) flowOf(null) else service.observeBalance(kind).map { kind to it }
            }
            .onEach { reading -> reading?.let { (kind, balance) -> onDestinationKindBalance(kind, balance) } }
            .launchIn(viewModelScope)

        // Finish an interrupted Core → Platform send, if any (background, app-scoped).
        executor.resumePendingPlatformFunding()

        executor.state
            .onEach { execution ->
                val status = when (execution) {
                    ExternalSendExecution.Restoring -> ExternalSendStatus.Restoring
                    ExternalSendExecution.InterruptedByRestart ->
                        ExternalSendStatus.Done(ExternalSendResult.MayHaveGoneThrough, afterRestart = true)
                    ExternalSendExecution.Idle -> ExternalSendStatus.Idle
                    // An outcome being dismissed: no dialog, nothing can be sent yet.
                    ExternalSendExecution.Acknowledging -> ExternalSendStatus.Restoring
                    is ExternalSendExecution.Sending -> ExternalSendStatus.Sending(
                        hasShieldedLeg(execution.request.source, balanceKindOf(execution.request.destination))
                    )
                    is ExternalSendExecution.Finished -> if (returnsToAmount(execution)) {
                        ExternalSendStatus.Idle
                    } else {
                        ExternalSendStatus.Done(execution.result)
                    }
                }
                val wasEditable = _uiState.value.formEditable
                _uiState.update { it.copy(status = status) }
                if (execution is ExternalSendExecution.Finished && returnsToAmount(execution)) {
                    onTopUpMinimumRefused()
                }
                // Back to editing (a send not sent, acknowledged): the mode may have changed
                // while the form was held, so its rules are applied now.
                if (!wasEditable && _uiState.value.formEditable && _uiState.value.advancedMode != null) {
                    applyModeToForm()
                }
            }
            .launchIn(viewModelScope)
    }

    /** The first read starts the flow ([restoreOrSeed]); a later switch applies [applyModeToForm]. */
    private fun onAdvancedModeChanged(advanced: Boolean) {
        val firstRead = _uiState.value.advancedMode == null
        _uiState.update { it.copy(advancedMode = advanced) }
        if (firstRead) {
            restoreOrSeed()
            return
        }
        applyModeToForm()
    }

    /**
     * Applies the current mode to the form: clipboard suggestions it does not send to are
     * dropped; while the form is editable, a destination it does not send to returns the flow
     * to the address page (which says why), and a source it does not list is re-picked. A
     * running or unacknowledged send keeps what it shows (Continue re-checks the mode); this
     * runs again once the form is editable ([executor] status collector).
     */
    private fun applyModeToForm() {
        _uiState.update { state ->
            state.copy(
                clipboardEntries = state.clipboardEntries.filter { entry -> offersInClipboard(entry, state) }
            )
        }
        val state = _uiState.value
        if (!state.formEditable) return
        val destination = state.destination
        if (state.step == ExternalSendStep.AMOUNT && destination != null &&
            !state.allowsBalance(balanceKindOf(destination))
        ) {
            feeJob?.cancel()
            _uiState.update { it.copy(step = ExternalSendStep.ADDRESS, confirm = null, showSourceSheet = false) }
            savedState[KEY_STEP] = ExternalSendStep.ADDRESS.name
            return
        }
        if (state.source !in state.sources && state.confirm != null) {
            onDismissConfirm()
        }
        autoPickSource()
    }

    private fun restoreOrSeed() {
        // A chosen contact: their address is resolved again on a restore (it may have been
        // paid meanwhile), with the amount the user had typed.
        savedState.get<String>(ARG_CONTACT_USER_ID)?.takeIf { it.isNotBlank() }?.let { userId ->
            val restoring = savedState.get<Boolean>(KEY_SEEDED) == true
            savedState[KEY_SEEDED] = true
            seedContact(userId, restoreAmount = restoring)
            return
        }
        if (savedState.get<Boolean>(KEY_SEEDED) != true) {
            savedState[KEY_SEEDED] = true
            val prefill = savedState.get<String>(ARG_PREFILL)
            if (!prefill.isNullOrBlank()) {
                setAddress(prefill)
                val parse = _uiState.value.addressParse
                // A destination this mode does not send to stays on the address page, which says why.
                if (parse is DestinationParse.Valid && _uiState.value.canContinueAddress) {
                    openOnAmountStep(parse.destination, parse.amount)
                }
            }
            return
        }
        // Process restore: rebuild from what was saved.
        val address = savedState.get<String>(KEY_ADDRESS).orEmpty()
        setAddress(address)
        val parse = _uiState.value.addressParse
        if (savedState.get<String>(KEY_STEP) == ExternalSendStep.AMOUNT.name &&
            parse is DestinationParse.Valid &&
            _uiState.value.canContinueAddress
        ) {
            val source = savedState.get<String>(KEY_SOURCE)
                ?.let { name -> SendBalance.entries.firstOrNull { it.name == name } }
            val chosen = savedState.get<Boolean>(KEY_SOURCE_CHOSEN) == true && source != null
            // Read before enterAmountStep, which saves its own (reset) amount.
            val amountText = savedState.get<String>(KEY_AMOUNT) ?: "0"
            val dashMode = savedState.get<Boolean>(KEY_DASH_MODE) ?: true
            val maxAmount = savedState.get<Long>(KEY_MAX_DUFFS)?.let(::Dash)
            val maxPending = maxAmount == null && savedState.get<Boolean>(KEY_MAX_PENDING) == true
            val pinnedAmount = savedState.get<Long>(KEY_PINNED_DUFFS)?.let(::Dash)
            enterAmountStep(parse.destination, amount = null)
            // A saved source this mode does not offer (Advanced mode switched off) is not
            // restored, nor an Identity pick for a user already known to have no identity.
            // While the identity is still unknown the pick is restored, and kept until it is
            // known ([autoPickSource]).
            val identityAbsent = source == SendBalance.IDENTITY && _uiState.value.hasIdentity == false
            if (chosen && source != null && _uiState.value.allowsBalance(source) && !identityAbsent) {
                selectSource(source, byUser = true)
            }
            // A saved Max is exact only for the source it was read for. When another source is
            // selected now, it becomes a pending Max of that source, as a source switch does
            // ([selectSource]). Otherwise restoring the source must not turn the saved Max into
            // a pending one.
            val maxFollows = maxAmount != null && source != _uiState.value.source
            // The quick send restores no amount: it opens with the balances hidden again, and
            // an amount entered after the PIN (an exact Max above all) would show them.
            val dropAmount = maxFollows || _uiState.value.quickSend
            _uiState.update {
                it.copy(
                    amountText = if (dropAmount) "0" else amountText,
                    dashMode = dashMode,
                    maxAmount = if (dropAmount) null else maxAmount,
                    maxPending = !it.quickSend && (maxPending || maxFollows),
                    pinnedAmount = if (dropAmount) null else pinnedAmount
                )
            }
            saveAmount()
            // The source's Max may already have been read before the pending Max was restored:
            // read it again so the restored pending Max resolves.
            if (_uiState.value.maxPending) restartBalance()
        }
    }

    // ── Address step ─────────────────────────────────────────────────────────

    /**
     * The user typed, pasted, picked or scanned [input]. Ignored until the mode is first read:
     * the prefill or a process restore is applied then ([restoreOrSeed]), and an edit made
     * before it would be overwritten, or combined with the restored amount and source.
     */
    fun onAddressChanged(input: String) {
        if (!_uiState.value.acceptsInput) return
        setAddress(input)
    }

    /**
     * A prefilled destination (a scan on the Send tab or Home, a payment link) opens straight on
     * the amount step: the user never saw the address page, so Back from the amount step leaves
     * the flow, back to the screen that opened it ([onBack]). Saved for a process restore.
     */
    private fun openOnAmountStep(destination: SendDestination, amount: Dash?) {
        savedState[KEY_OPENED_ON_AMOUNT] = true
        enterAmountStep(destination, amount)
    }

    private fun setAddress(input: String) {
        val parse = detectSendDestination(input, network)
        _uiState.update {
            it.copy(
                addressInput = input,
                addressParse = parse,
                addressIsPaymentRequest = parse is DestinationParse.Invalid && isLegacyPaymentRequest(input, network),
                addressIsConnectLink = parse is DestinationParse.Invalid && isConnectLink(input.trim()),
                clipboardShown = it.clipboardShown && input.isEmpty()
            )
        }
        savedState[KEY_ADDRESS] = input
    }

    /**
     * The user tapped "Show clipboard": [text] is the clipboard's text, read only on that tap.
     * Only tokens that are destinations of this network are offered. This runs on the main
     * thread, so the text and the number of tokens validated are bounded first
     * ([boundedClipboardText], which drops a token the cut would split, and
     * [MAX_CLIPBOARD_TOKENS]), and validation stops at the
     * [MAX_CLIPBOARD_ENTRIES]th entry.
     */
    fun onClipboardRead(text: String?) {
        // Before the mode is read nothing could be picked (see [ExternalSendUIState.acceptsInput]).
        if (!_uiState.value.acceptsInput) return
        val entries = boundedClipboardText(text.orEmpty())
            .splitToSequence(WHITESPACE)
            .filter { it.isNotEmpty() }
            .take(MAX_CLIPBOARD_TOKENS)
            .filter { token -> offersInClipboard(token, _uiState.value) }
            .distinct()
            .take(MAX_CLIPBOARD_ENTRIES)
            .toList()
        _uiState.update { it.copy(clipboardShown = true, clipboardEntries = entries) }
    }

    /**
     * Whether the clipboard offers [token]: a destination [state]'s mode sends to, or a payment
     * request the older Send screen owns ([isLegacyPaymentRequest]).
     */
    private fun offersInClipboard(token: String, state: ExternalSendUIState): Boolean {
        val parse = detectSendDestination(token, network)
        return if (parse is DestinationParse.Valid) {
            state.allowsBalance(balanceKindOf(parse.destination))
        } else {
            parse is DestinationParse.Invalid && isLegacyPaymentRequest(token, network)
        }
    }

    fun onClipboardEntrySelected(entry: String) {
        if (!_uiState.value.acceptsInput) return
        onAddressChanged(entry)
        _uiState.update { it.copy(clipboardShown = false, clipboardEntries = emptyList()) }
    }

    /**
     * Continue on the address page: a destination opens the amount page; a payment request the
     * older Send screen owns ([ExternalSendUIState.addressIsPaymentRequest]) is returned for the
     * screen to open there (as the address page's scanner does), and this flow stays as it is.
     */
    fun onAddressContinue(): String? {
        val state = _uiState.value
        if (!state.canContinueAddress) return null
        if (state.addressIsPaymentRequest) return state.addressInput.trim()
        val parse = state.addressParse
        if (parse is DestinationParse.Valid) {
            enterAmountStep(parse.destination, parse.amount)
        }
        return null
    }

    private fun enterAmountStep(destination: SendDestination, amount: Dash?) {
        // Never a destination this mode does not send to (see canContinueAddress).
        if (!_uiState.value.allowsBalance(balanceKindOf(destination))) return
        val previous = _uiState.value.destination
        val sameDestination = previous == destination
        _uiState.update {
            it.copy(
                step = ExternalSendStep.AMOUNT,
                destination = destination,
                destinationIsOwnIdentity = if (sameDestination) it.destinationIsOwnIdentity else null,
                destinationKindBalance = if (sameDestination) it.destinationKindBalance else null,
                identityResolution = if (sameDestination) it.identityResolution else null,
                coreTopUpRoute = if (sameDestination) it.coreTopUpRoute else null,
                sourceChosenByUser = it.sourceChosenByUser && sameDestination,
                amountText = amount?.toKeypadString() ?: if (sameDestination) it.amountText else "0",
                dashMode = if (amount != null) true else it.dashMode,
                // A new destination (or a URI amount) resets the amount, Max and a pending Max with it.
                maxAmount = if (sameDestination && amount == null) it.maxAmount else null,
                maxPending = sameDestination && amount == null && it.maxPending,
                // A URI amount is exact; it stays pinned until the user edits it.
                pinnedAmount = amount ?: if (sameDestination) it.pinnedAmount else null,
                confirm = null,
                showSourceSheet = false
            )
        }
        savedState[KEY_STEP] = ExternalSendStep.AMOUNT.name
        saveAmount()
        if (!sameDestination || _uiState.value.identityResolution == null) {
            checkIdentity(destination)
        }
        // Re-read on every entry: a lock may have been built or completed since.
        checkCoreTopUpRoute(destination)
        // A chosen contact is already resolved ([seedContact]); a link's user is looked up here.
        if (_uiState.value.contactUserId == null) {
            resolvePayee(
                username = if (destination is SendDestination.Core) {
                    coreUriUsername(_uiState.value.addressInput, network)
                } else {
                    null
                },
                destination = destination,
                force = false
            )
        }
        if (!autoPickSource()) {
            restartBalance()
        }
    }

    /**
     * Who the link's DashPay [username] names ([ContactPayeeResolver]): a contact is paid at their
     * contact address from Core ([ExternalSendUIState.sources]), and nothing can be confirmed
     * until the answer is in ([ExternalSendUIState.payeeBlocks]). A known answer for the same
     * username is kept unless [force] (a retry, or a contact address that turned out paid).
     */
    private fun resolvePayee(username: String?, destination: SendDestination, force: Boolean) {
        val state = _uiState.value
        val known = state.payee != null && state.payee !is PayeeLookup.Unavailable
        if (!force && username == state.payeeUsername && (username == null || known)) return
        payeeJob?.cancel()
        _uiState.update { it.copy(payeeUsername = username, payee = null, confirm = null) }
        if (username == null) return
        payeeJob = viewModelScope.launch {
            val result = contactPayees.lookup(username)
            val current = _uiState.value
            // An answer for a link the user has since left is dropped.
            if (current.payeeUsername != username || current.destination != destination) return@launch
            _uiState.update { it.copy(payee = result) }
            // A contact is paid from Core only: a source the list no longer offers is replaced.
            autoPickSource()
        }
    }

    /**
     * The contact [userId] (the profile sheet's Pay): resolved to their contact address, then
     * the amount step opens on it, Core only ([ExternalSendUIState.sources]). Until then the
     * screen says it is checking, and a failed lookup offers a retry ([onRetryPayee]).
     * [restoreAmount]: a process restore, which brings back the amount the user had typed.
     */
    private fun seedContact(userId: String, restoreAmount: Boolean) {
        payeeJob?.cancel()
        _uiState.update { it.copy(contactUserId = userId, payee = null, confirm = null) }
        payeeJob = viewModelScope.launch {
            val result = contactPayees.lookupUserId(userId)
            if (_uiState.value.contactUserId != userId) return@launch
            val contact = result as? PayeeLookup.Contact
            if (contact == null) {
                _uiState.update { it.copy(payee = result) }
                return@launch
            }
            val destination = SendDestination.Core(contact.address.address.toBase58())
            if (_uiState.value.step == ExternalSendStep.AMOUNT) {
                // A re-resolve (the last address turned out paid): the next address, same form.
                _uiState.update { it.copy(payee = contact, destination = destination) }
                return@launch
            }
            val amountText = savedState.get<String>(KEY_AMOUNT)
            val dashMode = savedState.get<Boolean>(KEY_DASH_MODE)
            _uiState.update { it.copy(payee = contact) }
            openOnAmountStep(destination, amount = null)
            if (restoreAmount && amountText != null) {
                _uiState.update { it.copy(amountText = amountText, dashMode = dashMode ?: it.dashMode) }
                saveAmount()
            }
        }
    }

    /** Retry a payee lookup that could not be read ([PayeeLookup.Unavailable]). */
    fun onRetryPayee() {
        val state = _uiState.value
        if (state.payee !is PayeeLookup.Unavailable) return
        state.contactUserId?.let {
            seedContact(it, restoreAmount = false)
            return
        }
        val destination = state.destination ?: return
        resolvePayee(state.payeeUsername, destination, force = true)
    }

    // ── Amount step ──────────────────────────────────────────────────────────

    fun onKeyInput(key: String) {
        val state = _uiState.value
        if (!state.formEditable) return
        // Editing a Max amount edits what is on show.
        val base = if (state.isMax) displayTextFor(state.amount, state.dashMode, state.rate) else state.amountText
        val decimals = if (state.dashMode) DASH_DECIMALS else FIAT_DECIMALS
        val text = processAmountKeyInput(base, key, decimals)
        // A key the keypad rejected (text unchanged) keeps the exact amount; any key cancels a
        // pending Max (the user is entering an amount themselves).
        if (text == state.amountText && !state.isMax && !state.maxPending) return
        _uiState.update { it.copy(amountText = text, maxAmount = null, maxPending = false, pinnedAmount = null) }
        saveAmount()
    }

    fun onCurrencySelected(dashMode: Boolean) {
        val state = _uiState.value
        if (state.dashMode == dashMode) return
        if (!dashMode && state.rate == null) return
        val amount = state.amount
        val text = if (amount.isZero) "0" else displayTextFor(amount, dashMode, state.rate)
        // Switching the currency shown never changes what is sent: the exact amount stays
        // pinned (Max already is) until the user edits it.
        _uiState.update {
            it.copy(
                dashMode = dashMode,
                amountText = text,
                pinnedAmount = if (amount.isZero || state.isMax) null else amount
            )
        }
        saveAmount()
    }

    fun onMaxClick() {
        val state = _uiState.value
        // The fragment authenticates first ([onBalanceRevealed]): Max tells the balance.
        if (state.balanceHidden) return
        val max = state.maxSendable ?: return
        if (!state.formEditable) return
        _uiState.update {
            it.copy(
                maxAmount = max,
                maxPending = false,
                pinnedAmount = null,
                amountText = displayTextFor(max, it.dashMode, it.rate),
                // Max is all of this source: tapping it keeps the source, as picking it would.
                // A late balance read never moves the payment to another source, and a restore
                // brings back this source with its exact Max ([restoreOrSeed]).
                sourceChosenByUser = true
            )
        }
        savedState[KEY_SOURCE_CHOSEN] = true
        saveAmount()
    }

    /**
     * The user authenticated in the quick send: the balances show
     * ([ExternalSendUIState.balanceHidden]), and the default source follows them again, unless
     * [keepSource]: the authentication was for Max, which is all of the source it was tapped
     * on ([onMaxClick]), so that source stays.
     */
    fun onBalanceRevealed(keepSource: Boolean = false) {
        if (!_uiState.value.balanceHidden) return
        _uiState.update { it.copy(balanceRevealed = true, sourceChosenByUser = it.sourceChosenByUser || keepSource) }
        if (keepSource) savedState[KEY_SOURCE_CHOSEN] = true
        autoPickSource()
    }

    /**
     * After the confirm's authentication of an amount entered while the balances were hidden
     * ([ExternalSendUIState.balanceHidden]): whether the source covers it, now that the funds
     * may be read. If not, the confirm sheet closes back to the amount page, which now says
     * "Insufficient funds" (or shows the default source that covers it); nothing is sent, and
     * a new Confirm asks for the PIN again. The [request] confirmed is checked, not the amount
     * page's: a fiat amount converts at the live rate, which may have moved during the PIN.
     */
    fun coversConfirmedAmount(request: ExternalSendRequest): Boolean {
        val state = _uiState.value
        val limit = state.limit
        val covered = state.source == request.source &&
            limit != null &&
            !request.amount.isGreaterThan(limit) &&
            state.balance?.let { request.amount.isGreaterThan(it) } != true
        if (covered) return true
        onDismissConfirm()
        autoPickSource()
        return false
    }

    fun onShowSourceSheet() {
        if (_uiState.value.finished) return
        _uiState.update { it.copy(showSourceSheet = true) }
    }

    fun onDismissSourceSheet() {
        _uiState.update { it.copy(showSourceSheet = false) }
    }

    /** Only a source that is listed and can pay the destination can be picked. */
    fun onSourceSelected(source: SendBalance) {
        val state = _uiState.value
        if (state.finished) return
        if (source !in state.sources || state.supportOf(source) != SendSupport.SUPPORTED) return
        selectSource(source, byUser = true)
        _uiState.update { it.copy(showSourceSheet = false) }
    }

    fun onRetryIdentity() {
        val destination = _uiState.value.destination as? SendDestination.Identity ?: return
        _uiState.update { it.copy(identityResolution = null) }
        checkIdentity(destination)
    }

    private fun selectSource(source: SendBalance, byUser: Boolean) {
        val changed = _uiState.value.source != source
        _uiState.update {
            // Max follows the source: the old source's Max is never kept as an amount for the new
            // one. Until the new source's Max is read the amount is zero (Continue stays disabled).
            val followMax = changed && (it.isMax || it.maxPending)
            it.copy(
                source = source,
                sourceChosenByUser = it.sourceChosenByUser || byUser,
                maxAmount = if (changed) null else it.maxAmount,
                maxPending = if (changed) followMax else it.maxPending,
                pinnedAmount = if (followMax) null else it.pinnedAmount,
                amountText = if (followMax) "0" else it.amountText,
                balance = if (changed) null else it.balance,
                maxSendable = if (changed) null else it.maxSendable
            )
        }
        saveAmount()
        savedState[KEY_SOURCE] = source.name
        savedState[KEY_SOURCE_CHOSEN] = _uiState.value.sourceChosenByUser
        if (changed || balanceJob == null) {
            restartBalance()
        }
        watchDestinationKindBalance()
    }

    /**
     * Until the user picks a source: the destination's own kind if it can pay, otherwise the
     * first supported one in Core, Shielded, Platform, Identity order ([defaultSendSource]). A
     * user's pick that is no longer listed (identity gone, Advanced mode off) is dropped, but
     * an Identity pick is kept while the identity is unknown ([ExternalSendUIState.hasIdentity]
     * null: not read yet, or a failed read): only a confirmed absence drops it. Continue stays
     * blocked meanwhile (the source is not listed). Returns whether the balance observation
     * was restarted.
     */
    private fun autoPickSource(): Boolean {
        val state = _uiState.value
        val destination = state.destination ?: return false
        val identityUnknown = state.source == SendBalance.IDENTITY &&
            state.hasIdentity == null &&
            state.allowsBalance(SendBalance.IDENTITY)
        if (state.sourceChosenByUser && (state.source in state.sources || identityUnknown)) return false
        // Never under an open confirm sheet: it shows (and Confirm sends) the request built from
        // the current source. A pick that is no longer listed closes the sheet elsewhere.
        if (state.confirm != null && state.source in state.sources) return false
        val pick = defaultSendSource(
            state.sources,
            balanceKindOf(destination),
            // The own kind only when it can cover what is asked: a smaller own-kind balance
            // must not replace a source that pays the request. While the quick send hides the
            // balances the own kind whatever it holds: a pick that follows the amount would
            // tell whether that balance covers it.
            ownKindFunded = state.balanceHidden ||
                state.destinationKindBalance?.let { it.isPositive && it >= state.amount } == true
        ) {
            state.supportOf(it) == SendSupport.SUPPORTED
        }
        if (state.sourceChosenByUser) {
            _uiState.update { it.copy(sourceChosenByUser = false) }
        }
        if (pick == state.source && balanceJob != null) {
            watchDestinationKindBalance()
            return false
        }
        selectSource(pick, byUser = false)
        return true
    }

    /**
     * Watch the destination's own-kind balance ([ExternalSendUIState.destinationKindBalance])
     * while another source is selected; the selected source's read ([restartBalance]) covers it
     * when it is the own kind, so a polled Platform or Identity balance is never read twice.
     */
    private fun watchDestinationKindBalance() {
        val state = _uiState.value
        val kind = state.destination?.let(::balanceKindOf)
        ownKindToWatch.value = kind?.takeIf { it != state.source && it in state.sources }
    }

    /**
     * A read of the destination's own-kind balance. An unknown read keeps the last known value;
     * a new value can change the default source ([autoPickSource]) until the user picks one.
     */
    private fun onDestinationKindBalance(kind: SendBalance, balance: Dash?) {
        val state = _uiState.value
        if (balance == null || state.destination?.let(::balanceKindOf) != kind) return
        if (balance == state.destinationKindBalance) return
        _uiState.update { it.copy(destinationKindBalance = balance) }
        autoPickSource()
    }

    /** Observe the selected source's balance and re-read Max on every balance change. */
    private fun restartBalance() {
        balanceJob?.cancel()
        val state = _uiState.value
        val destinationKind = balanceKindOf(state.destination ?: return)
        val source = state.source
        val generation = ++balanceGeneration
        balanceJob = service.observeBalance(source)
            .onEach { balance ->
                if (generation == balanceGeneration) {
                    _uiState.update { it.copy(balance = balance) }
                    if (source == destinationKind) onDestinationKindBalance(source, balance)
                }
            }
            .transformLatest { balance ->
                if (balance == null) {
                    emit(balance to null)
                    return@transformLatest
                }
                val max = service.maxSendable(source, destinationKind)
                emit(balance to max)
                // For a pair whose Max is its bound, an unknown Max blocks Continue, and the
                // balance feed is distinct: an unchanged balance never re-reads it. So a failed
                // read is retried on the balance poll cadence until it is known. Core → Core too:
                // its Max is unknown while the payable-coin count behind its fee reserve cannot
                // be read, which an unchanged balance would never re-read either; only for a
                // balance a Max could exist for, so an empty or CoinJoin-only wallet is not polled
                // ([retriesUnknownMax]). A Shielded → Core Max is unknown while the protocol
                // version cannot be read: it is re-read while that read itself fails, never while
                // the version is known and the Max a real "none" ([maxAwaitsProtocolVersion]),
                // after one immediate re-read once the probe passes ([retryUnknownMax]).
                retryUnknownMax(
                    initialMax = max,
                    retry = retriesUnknownMax(source, destinationKind, balance),
                    source = source,
                    destinationKind = destinationKind,
                    retryDelayMs = maxRetryDelayMs,
                    readWithdrawalCoreFee = { service.withdrawalCoreFee() },
                    readMax = { service.maxSendable(source, destinationKind) },
                    emitMax = { emit(balance to it) }
                )
            }
            .onEach { (balance, max) ->
                if (generation == balanceGeneration) onMaxSendable(balance, max)
            }
            .launchIn(viewModelScope)
    }

    /**
     * The selected source's [max] was read for its [balance] (null: the balance is not known yet).
     * A pending Max becomes that Max, exactly as [onMaxClick] sets it; a source with a known
     * balance but no positive Max drops the pending Max and leaves the amount at zero.
     */
    private fun onMaxSendable(balance: Dash?, max: Dash?) {
        val before = _uiState.value.maxPending
        _uiState.update {
            when {
                !it.maxPending || balance == null -> it.copy(maxSendable = max)
                max != null && max.isPositive -> it.copy(
                    maxSendable = max,
                    maxAmount = max,
                    maxPending = false,
                    pinnedAmount = null,
                    amountText = displayTextFor(max, it.dashMode, it.rate)
                )
                else -> it.copy(maxSendable = max, maxPending = false, amountText = "0", pinnedAmount = null)
            }
        }
        if (before) saveAmount()
    }

    private fun checkIdentity(destination: SendDestination) {
        identityJob?.cancel()
        ownIdentityJob?.cancel()
        if (destination !is SendDestination.Identity) return
        val id = destination.identityIdBase58
        identityJob = viewModelScope.launch {
            val resolution = service.resolveIdentity(id)
            if (_uiState.value.destination == destination) {
                _uiState.update { it.copy(identityResolution = resolution) }
            }
        }
        ownIdentityJob = viewModelScope.launch {
            val own = service.isOwnIdentity(id)
            if (_uiState.value.destination == destination) {
                _uiState.update { it.copy(destinationIsOwnIdentity = own) }
                autoPickSource()
            }
        }
    }

    /**
     * Read [ExternalSendUIState.coreTopUpRoute] for [destination] (off the main thread, in the
     * service). A read for an earlier destination is cancelled, and a result lands only while
     * [destination] is still the one shown, so a stale route never applies to another identity.
     * The route on show is kept until the new one lands: it was read for this same identity.
     */
    private fun checkCoreTopUpRoute(destination: SendDestination) {
        topUpRouteJob?.cancel()
        topUpRouteJob = null
        if (destination !is SendDestination.Identity) return
        val id = destination.identityIdBase58
        topUpRouteJob = viewModelScope.launch {
            val route = service.coreTopUpRoute(id)
            _uiState.update { if (it.destination == destination) it.copy(coreTopUpRoute = route) else it }
        }
    }

    /**
     * [request]'s amount is below the least its pair accepts now: the static minimum, or the Core
     * top-up minimum once a new lock is known for the shown destination ([coreTopUpMinimumAmount]).
     * A route that lands while the sheet is open is applied here, so Confirm closes the sheet
     * instead of doing nothing.
     */
    private fun belowMinimumNow(request: ExternalSendRequest): Boolean {
        val state = _uiState.value
        val kind = balanceKindOf(request.destination)
        val route = state.coreTopUpRoute.takeIf { state.destination == request.destination }
        val minimum = minimumSendAmount(request.source, kind)
            ?: coreTopUpMinimumAmount(request.source, kind, route)
        return minimum != null && request.amount.isLessThan(minimum)
    }

    /**
     * A finished send that goes back to the amount instead of an outcome: the top-up minimum
     * refusal ([isTopUpMinimumRefusal]) of a request to the destination on show. Any other screen
     * state (another destination) shows it as a Not sent outcome, so the user still learns the
     * top-up was not sent.
     */
    private fun returnsToAmount(execution: ExternalSendExecution.Finished): Boolean =
        isTopUpMinimumRefusal(execution.result) && _uiState.value.destination == execution.request.destination

    /**
     * The send to the destination on show was refused as a new top-up lock below the minimum
     * ([isTopUpMinimumRefusal]): nothing was sent. Back to the amount, as a Not sent outcome
     * acknowledged (Max dropped, its amount kept), with the route a new lock for that destination
     * (the one on show, [returnsToAmount]) so the page shows BelowMinimum and Continue stays
     * blocked. No outcome screen, and no route re-read now (a read in flight is dropped): the send just established the new lock.
     */
    private fun onTopUpMinimumRefused() {
        topUpRouteJob?.cancel()
        topUpRouteJob = null
        feeJob?.cancel()
        _uiState.update {
            it.copy(
                confirm = null,
                coreTopUpRoute = CoreTopUpRoute.NEW_LOCK,
                maxAmount = null,
                maxPending = false,
                pinnedAmount = if (it.isMax) it.amount else it.pinnedAmount
            )
        }
        saveAmount()
        executor.acknowledge()
    }

    // ── Confirm and send ─────────────────────────────────────────────────────

    /**
     * Continue: opens the confirm sheet at once, never waiting. For a Core → Identity send it also
     * starts a fresh top-up route read ([checkCoreTopUpRoute], not awaited) whose result replaces
     * the cached route when it lands, so a stale UNKNOWN or RESUMES_LOCK is always re-checked. A
     * new lock that lands while the sheet is open makes Confirm ([confirmedRequest], [submit])
     * close it back to the amount page with BelowMinimum. A Confirm before the read lands
     * proceeds; [SdkTransparentTopUp]'s send-time check refuses a sub-minimum new lock.
     */
    fun onAmountContinue() {
        val state = _uiState.value
        if (!state.canContinueAmount) return
        val destination = state.destination ?: return
        openConfirm(state, destination)
        if (state.source == SendBalance.CORE && destination is SendDestination.Identity) {
            checkCoreTopUpRoute(destination)
        }
    }

    private fun openConfirm(state: ExternalSendUIState, destination: SendDestination) {
        // The SDK wallet is captured here, without suspending: the send is refused unless the
        // same wallet is still bound when it runs.
        // A contact is paid at their contact address, never the link's ([PayeeLookup.Contact]).
        val contact = state.contactPayee
        val request = ExternalSendRequest(
            state.source,
            contact?.let { SendDestination.Core(it.address.address.toBase58()) } ?: destination,
            state.amount,
            state.isMax,
            service.currentWalletIdOrNull(),
            contactPayment = contact?.address
        )
        _uiState.update { it.copy(confirm = ExternalSendConfirm(request)) }
        feeJob?.cancel()
        feeJob = viewModelScope.launch {
            val feeIncluded = ExternalSendConfirm(request).feeIncluded
            while (true) {
                val fee = service.estimateFee(request.source, balanceKindOf(request.destination), request.isMax)
                val withdrawalCoreFee = confirmedWithdrawalCoreFee(
                    request.source,
                    request.destination is SendDestination.Core,
                    fee
                ) { service.withdrawalCoreFee() }
                var shown: ExternalSendConfirm? = null
                _uiState.update { state ->
                    val confirm = state.confirm
                    // Matched against the sheet's request with the fee it carries removed: an
                    // unusable Max fee is re-read below while the same sheet is open.
                    if (confirm != null && confirm.request.copy(coreMaxFee = null, withdrawalCoreFee = null) == request) {
                        // A Core → Core Max pays the recipient the amount minus exactly this fee,
                        // so the request carries it; a withdrawal to Core carries the Core fee
                        // rule its figures use. A Confirm captured before they arrived no longer
                        // matches the sheet and is refused ([submit]).
                        val confirmed = request.copy(
                            coreMaxFee = if (feeIncluded) fee?.fee else null,
                            withdrawalCoreFee = withdrawalCoreFee
                        )
                        val updated = confirm.copy(request = confirmed, fee = fee, feeLoading = false)
                        shown = updated
                        state.copy(confirm = updated)
                    } else {
                        state
                    }
                }
                // A Core → Core Max cannot be confirmed until its fee is known and leaves the
                // recipient at least the dust limit ([ExternalSendConfirm.canConfirm]). The fee
                // can be unknown, or briefly too high while the payable-coin count still counts
                // outputs not yet attributed to an account, and nothing else re-reads it while
                // the sheet stays open: retry it on the balance poll cadence. A withdrawal to Core
                // likewise waits for its Core fee rule (an unknown protocol version). Every other
                // fee is informational.
                if (shown?.canConfirm != false) break
                delay(maxRetryDelayMs)
            }
        }
    }

    fun onDismissConfirm() {
        feeJob?.cancel()
        _uiState.update { it.copy(confirm = null) }
    }

    /**
     * The request the confirm sheet shows, captured BEFORE authentication so the send is
     * exactly what the user confirmed; null when there is nothing to confirm. When the source
     * balance became unknown with the sheet up (e.g. a shielded spend began reconciling), the
     * sheet is closed (as [onDismissConfirm]) and null returned, so Confirm returns the user to
     * the amount step instead of doing nothing; [submit] re-checks the same after authentication.
     * So is a request below its pair's minimum as known now ([belowMinimumNow]: a Core top-up
     * route that landed after the sheet opened), and the amount page then shows BelowMinimum.
     */
    fun confirmedRequest(): ExternalSendRequest? {
        val state = _uiState.value
        val confirm = state.confirm ?: return null
        if (state.balance == null) {
            onDismissConfirm()
            return null
        }
        // A route read after the sheet opened (Continue's wait timed out) can rule the amount
        // out: back to the amount page, which says why.
        if (belowMinimumNow(confirm.request)) {
            onDismissConfirm()
            return null
        }
        return confirm.request.takeIf { state.canContinueAmount && confirm.canConfirm }
    }

    /**
     * Authenticated: send [request]. Refused unless it is still the request on the confirm
     * sheet (the sheet was dismissed or replaced while authenticating), and while the source
     * balance is unknown — e.g. a shielded spend began reconciling during authentication
     * (`sendableShieldedBalance`). Only that readiness is re-checked, not the live amount: the
     * captured [request] is what the user authorized. That refusal closes the sheet (as
     * [onDismissConfirm]), so the user lands back on the amount step instead of re-authenticating
     * against a Confirm that does nothing. The same for a request below its pair's minimum as
     * known now ([belowMinimumNow]).
     */
    fun submit(request: ExternalSendRequest): Boolean {
        val state = _uiState.value
        if (state.confirm?.request != request) return false
        if (state.balance == null || belowMinimumNow(request)) {
            onDismissConfirm()
            return false
        }
        if (!executor.submit(request)) return false
        _uiState.update { it.copy(confirm = null) }
        return true
    }

    /**
     * Whether [txId] is still the sent outcome to open in the transaction result screen. The
     * caller opens it and then calls [onResultAcknowledged] in the same main-thread turn, which
     * clears it, so it is opened once.
     */
    fun takeTransactionResult(txId: String): Boolean = _uiState.value.openTransactionResult == txId

    /**
     * The user closed the outcome. Not sent → back to editing the amount; every other outcome
     * is terminal and the flow ends (the fragment leaves).
     */
    fun onResultAcknowledged() {
        val status = _uiState.value.status as? ExternalSendStatus.Done ?: return
        val result = status.result
        if (result is ExternalSendResult.NotSent && result.reason == NotSentReason.MAX_FEE_CHANGED) {
            // The Max could not be sent at the estimated fee and no lower amount can be priced:
            // a Max on this form is cleared so the user enters a smaller amount (nothing is put
            // in its place). A form that is not a Max (a reopened screen on another pair) keeps
            // its own amount.
            executor.acknowledge()
            _uiState.update {
                if (it.isMax) it.copy(maxAmount = null, maxPending = false, pinnedAmount = null, amountText = "0") else it
            }
            saveAmount()
        } else if (result is ExternalSendResult.NotSent) {
            executor.acknowledge()
            // The send may have built or completed a top-up lock (an earlier one completed
            // instead, say): what the next top-up would do is read again.
            _uiState.value.destination?.let(::checkCoreTopUpRoute)
            // The contact's address turned out paid (or claimed) meanwhile: resolve their next one.
            if (status.result.reason == NotSentReason.CONTACT_ADDRESS_USED) {
                val state = _uiState.value
                val userId = state.contactUserId
                if (userId != null) {
                    seedContact(userId, restoreAmount = false)
                } else {
                    state.destination?.let { resolvePayee(state.payeeUsername, it, force = true) }
                }
            }
            // Max is chosen again deliberately; the amount it was stays exact.
            _uiState.update {
                it.copy(
                    maxAmount = null,
                    maxPending = false,
                    pinnedAmount = if (it.isMax) it.amount else it.pinnedAmount
                )
            }
            saveAmount()
        } else {
            // Set before the executor can reach Idle, so the form never lights up in between.
            savedState[KEY_FINISHED] = true
            _uiState.update { it.copy(finished = true, showSourceSheet = false, confirm = null) }
            executor.acknowledge()
        }
    }

    /**
     * Back inside the flow: closes a sheet, or returns from the amount to the address page when
     * the user came from it. A flow opened on a prefilled destination leaves from the amount
     * step instead ([openOnAmountStep]). Returns false when the screen itself should be left
     * (the send, if any, continues).
     */
    fun onBack(): Boolean {
        val state = _uiState.value
        return when {
            state.status is ExternalSendStatus.Sending -> false
            // The flow is over: leave, never back to an editable address page.
            state.finished -> false
            state.confirm != null -> {
                onDismissConfirm()
                true
            }
            state.showSourceSheet -> {
                onDismissSourceSheet()
                true
            }
            // Opened on a prefilled destination: back to the screen that opened the flow.
            state.step == ExternalSendStep.AMOUNT && savedState.get<Boolean>(KEY_OPENED_ON_AMOUNT) == true -> false
            // Typed, pasted, picked from the clipboard or scanned on the address page: back to it.
            state.step == ExternalSendStep.AMOUNT -> {
                _uiState.update { it.copy(step = ExternalSendStep.ADDRESS) }
                savedState[KEY_STEP] = ExternalSendStep.ADDRESS.name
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
        savedState[KEY_MAX_PENDING] = state.maxPending
        savedState[KEY_PINNED_DUFFS] = state.pinnedAmount?.duffs
    }
}
