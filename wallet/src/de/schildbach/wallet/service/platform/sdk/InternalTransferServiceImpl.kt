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

import de.schildbach.wallet.data.WalletData
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.payments.FundingSelectionLock
import de.schildbach.wallet.payments.SubmissionMark
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.dash.wallet.common.money.Dash
import org.dash.wallet.common.util.readRetryDelayMs
import org.dash.wallet.common.util.retryReadErrors
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Seam over everything [InternalTransferServiceImpl] touches besides [ExternalSendService], so
 * the gating / own-destination / wallet-pinning orchestration is host-JVM unit-testable.
 */
internal interface InternalTransferSource {
    /** [SdkL1SendService.cutoverCommittedOrThrow]: throws when unreadable. */
    suspend fun cutoverCommittedOrThrow(): Boolean

    /** `USE_KOTLIN_SDK_SHIELDED`, error-preserving: throws when unreadable. */
    suspend fun shieldedEnabledOrThrow(): Boolean

    /** `USE_KOTLIN_SDK_SHIELDED` as it changes; a read error is thrown into the flow. */
    fun observeShieldedFlag(): Flow<Boolean?>

    /** The SDK wallet bound now (null when none, or not exactly one, is loaded). */
    suspend fun boundWalletIdOrNull(): String?

    /**
     * The user's registered identity (base58), null when there is none; throws when unreadable.
     * The stored id alone decides, whatever the position of the username workflow
     * ([observeOwnRegisteredIdentityId]): the identity whose Identity Shielded balance is shown.
     */
    suspend fun ownIdentityIdOrThrow(): String?

    /** [ownIdentityIdOrThrow] as it changes; a read error is thrown into the flow. */
    fun observeOwnIdentityId(): Flow<String?>

    /**
     * The wallet's own UNADVERTISED Core address (`WalletData.unadvertisedDestinationLive`, the
     * SDK engine's internal chain post-cutover), base58. Throws when none can be obtained; never
     * the advertised receive address. Blocking: call off the main thread.
     */
    fun unadvertisedCoreAddress(): String

    /**
     * [ShieldedBalanceService.withHeldOwnPlatformAddress]: runs [block] with an own Platform
     * address of [walletIdHex] from the SDK's address store that Receive never advertises (no
     * shielded flag or runtime needed), or null, held from Receive for the rest of the process,
     * whatever [block]'s outcome.
     */
    suspend fun <T> withHeldOwnPlatformAddress(
        walletIdHex: String,
        block: suspend (address: String?) -> T
    ): T

    /**
     * The identity ids (32 bytes each) the SDK wallet [walletIdHex] manages (not watched-only):
     * the ones it can sign for. Throws when unreadable (the wallet not loaded included).
     */
    suspend fun managedIdentityIds(walletIdHex: String): List<ByteArray>

    suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long?

    suspend fun shieldFromWallet(amount: Dash, walletIdHex: String): SdkWriteResult<ShieldFromWalletOutcome>
    suspend fun shieldFromCredits(amount: Dash, walletIdHex: String): SdkWriteResult<Unit>

    /** [ShieldedBalanceService.shieldFromIdentity]: the Type 21 self-shield from [identityId]. */
    suspend fun shieldFromIdentity(identityId: ByteArray, amount: Dash, walletIdHex: String): SdkWriteResult<Unit>

    // ── Out of a shielded balance: [ShieldedBalanceService]'s plan-bound moves ──

    /** [ShieldedBalanceService.transferBetweenOwnShieldedAccounts]. */
    suspend fun transferBetweenOwnShieldedAccounts(
        from: ShieldedPaySource,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit>

    /** [ShieldedBalanceService.withdrawOwnShieldedToCore]. */
    suspend fun withdrawOwnShieldedToCore(
        from: ShieldedPaySource,
        address: String,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit>

    /** [ShieldedBalanceService.unshieldOwnShieldedToPlatform]. */
    suspend fun unshieldOwnShieldedToPlatform(
        from: ShieldedPaySource,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit>

    /** [ShieldedBalanceService.topUpIdentityFromOwnShielded]. */
    suspend fun topUpIdentityFromOwnShielded(
        from: ShieldedPaySource,
        identityId: ByteArray,
        plan: ShieldedSpendPlan.Planned
    ): SdkWriteResult<Unit>

    // ── Identity Shielded (MO-1269): [ShieldedBalanceService]'s Identity Shielded moves ──

    /**
     * The Identity Shielded balance a transfer or Max may use:
     * [ShieldedBalanceService.observeIdentityShieldedBalance] read while the runtime is READY and
     * no shielded spend is reconciling, otherwise [IdentityShieldedBalance.Unknown]
     * ([shieldedBalanceSettled], the Shielded balance's rule).
     */
    fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance>

    /** [ShieldedBalanceService.shieldFromWalletToIdentityShielded]. */
    suspend fun shieldFromWalletToIdentityShielded(
        amount: Dash,
        walletIdHex: String
    ): SdkWriteResult<ShieldFromWalletOutcome>

    /** [ShieldedBalanceService.shieldFromCreditsToIdentityShielded]. */
    suspend fun shieldFromCreditsToIdentityShielded(amount: Dash, walletIdHex: String): SdkWriteResult<Unit>

    /** [ShieldedBalanceService.shieldFromIdentityToIdentityShielded]. */
    suspend fun shieldFromIdentityToIdentityShielded(
        identityId: ByteArray,
        amount: Dash,
        walletIdHex: String
    ): SdkWriteResult<Unit>
}

/** Production [InternalTransferSource]. */
internal class DashSdkInternalTransferSource(
    private val sdkService: DashSdkService,
    private val sdkL1SendService: SdkL1SendService,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val dashPayConfig: DashPayConfig,
    private val identityConfig: BlockchainIdentityConfig,
    private val walletData: WalletData
) : InternalTransferSource {

    override suspend fun cutoverCommittedOrThrow(): Boolean = sdkL1SendService.cutoverCommittedOrThrow()

    override suspend fun shieldedEnabledOrThrow(): Boolean = dashPayConfig.shieldedEnabledOrThrow()

    override fun observeShieldedFlag(): Flow<Boolean?> =
        flow { emitAll(dashPayConfig.observePreservingErrors(DashPayConfig.USE_KOTLIN_SDK_SHIELDED)) }

    override suspend fun boundWalletIdOrNull(): String? = sdkService.boundWalletIdOrNull()

    override suspend fun ownIdentityIdOrThrow(): String? = observeOwnIdentityId().first()

    override fun observeOwnIdentityId(): Flow<String?> = identityConfig.observeOwnRegisteredIdentityId()

    override fun unadvertisedCoreAddress(): String = walletData.unadvertisedDestinationLive().toBase58()

    override suspend fun <T> withHeldOwnPlatformAddress(
        walletIdHex: String,
        block: suspend (address: String?) -> T
    ): T = shieldedBalanceService.withHeldOwnPlatformAddress(walletIdHex, block)

    override suspend fun managedIdentityIds(walletIdHex: String): List<ByteArray> {
        // The PINNED wallet, never "whichever is current" (as the External Send's source).
        val wallet = checkNotNull(sdkService.startedWalletManager().wallets.value[walletIdHex]) {
            "SDK wallet not loaded"
        }
        return wallet.inMemoryIdentityStates().filter { !it.watched }.map { it.identityId }
    }

    override suspend fun shieldedFeeCredits(kind: ShieldedFeeKind): Long? =
        shieldedBalanceService.estimateShieldedFeeCredits(kind)

    override suspend fun shieldFromWallet(amount: Dash, walletIdHex: String) =
        shieldedBalanceService.shieldFromWallet(amount, walletIdHex)

    override suspend fun shieldFromCredits(amount: Dash, walletIdHex: String) =
        shieldedBalanceService.shieldFromCredits(amount, walletIdHex)

    override suspend fun shieldFromIdentity(identityId: ByteArray, amount: Dash, walletIdHex: String) =
        shieldedBalanceService.shieldFromIdentity(identityId, amount, walletIdHex)

    // Observed anew each time the balance settles: the account is read again after a spend, so
    // the amount read before it is never offered.
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeIdentityShieldedBalance(): Flow<IdentityShieldedBalance> =
        combine(
            shieldedBalanceService.shieldedSyncStatus,
            shieldedBalanceService.shieldedSpendReconciling,
            ::shieldedBalanceSettled
        ).distinctUntilChanged().flatMapLatest { settled ->
            if (settled) {
                shieldedBalanceService.observeIdentityShieldedBalance()
            } else {
                flowOf(IdentityShieldedBalance.Unknown)
            }
        }

    override suspend fun transferBetweenOwnShieldedAccounts(from: ShieldedPaySource, plan: ShieldedSpendPlan.Planned) =
        shieldedBalanceService.transferBetweenOwnShieldedAccounts(from, plan)

    override suspend fun withdrawOwnShieldedToCore(
        from: ShieldedPaySource,
        address: String,
        plan: ShieldedSpendPlan.Planned
    ) = shieldedBalanceService.withdrawOwnShieldedToCore(from, address, plan)

    override suspend fun unshieldOwnShieldedToPlatform(from: ShieldedPaySource, plan: ShieldedSpendPlan.Planned) =
        shieldedBalanceService.unshieldOwnShieldedToPlatform(from, plan)

    override suspend fun topUpIdentityFromOwnShielded(
        from: ShieldedPaySource,
        identityId: ByteArray,
        plan: ShieldedSpendPlan.Planned
    ) = shieldedBalanceService.topUpIdentityFromOwnShielded(from, identityId, plan)

    override suspend fun shieldFromWalletToIdentityShielded(amount: Dash, walletIdHex: String) =
        shieldedBalanceService.shieldFromWalletToIdentityShielded(amount, walletIdHex)

    override suspend fun shieldFromCreditsToIdentityShielded(amount: Dash, walletIdHex: String) =
        shieldedBalanceService.shieldFromCreditsToIdentityShielded(amount, walletIdHex)

    override suspend fun shieldFromIdentityToIdentityShielded(identityId: ByteArray, amount: Dash, walletIdHex: String) =
        shieldedBalanceService.shieldFromIdentityToIdentityShielded(identityId, amount, walletIdHex)
}

/**
 * Default [InternalTransferService]. Orchestration only: every money move is either an
 * [ExternalSendService.send] to the resolved OWN destination (that route's gating, pinning and
 * classification apply unchanged) or one of [ShieldedBalanceService]'s pinned self routes.
 *
 * Out of a shielded balance (Shielded or Identity Shielded), every route runs exactly the
 * [ShieldedSpendPlan.Planned] the user confirmed ([spendShielded]): one attempt, with the plan's own
 * notes, amount and fee. A plan that no longer holds sends nothing
 * ([NotSentReason.BALANCE_CHANGED]); no route tries another amount after the confirmation.
 *
 * Routes (all 12 pairs of [internalTransferSupport]):
 * - Core → Shielded: [ShieldedBalanceService.shieldFromWallet] (pinned) of `amount + pool fee`
 *   ([shieldPoolFeeDuffs]), so the own shielded balance receives the confirmed amount (the
 *   External Send's Core → Shielded convention). A lock that went out with the shield still
 *   pending is [ExternalSendResult.CompletesAutomatically].
 * - Core → Identity, Platform → Identity: [ExternalSendService.send] to
 *   the user's own identity id, only when the confirmed wallet manages it (not watched-only);
 *   otherwise Not sent, never the External Send's top-up of someone else's identity.
 * - Platform → Core, Identity → Core: [ExternalSendService.send] to the
 *   UNADVERTISED Core address ([InternalTransferSource.unadvertisedCoreAddress]); unavailable =
 *   Not sent. Platform → Core is the External Send's partial withdrawal: [amount] is the gross
 *   withdrawal (the asset unlock's Core fee comes out of it) and one below the withdrawal
 *   minimum is refused there before anything is signed.
 * - Shielded → Core: [ShieldedBalanceService.withdrawOwnShieldedToCore] to the same unadvertised
 *   Core address.
 * - Shielded → Platform: [ShieldedBalanceService.unshieldOwnShieldedToPlatform], to a held own
 *   Platform address.
 * - Shielded → Identity: [ShieldedBalanceService.topUpIdentityFromOwnShielded] of the user's own
 *   managed identity.
 * - Platform → Shielded: [ShieldedBalanceService.shieldFromCredits] (pinned).
 * - Identity → Shielded: [ShieldedBalanceService.shieldFromIdentity] (pinned), the Type 21
 *   self-shield (`shieldedShieldFromIdentity`) from the user's own identity, which must be one
 *   the confirmed wallet manages; the SDK refuses the wallet's own shielded address on the
 *   External Send's to-recipient Type 21. The fee is metered by Rust at execution (no estimate,
 *   no Max).
 * - Core → Platform, Identity → Platform: [ExternalSendService.send] to an own Platform address
 *   of the confirmed wallet that Receive never advertises
 *   ([ShieldedBalanceService.withHeldOwnPlatformAddress], no shielded flag needed), held from
 *   Receive from the pick on for the rest of the process ([toOwnPlatformAddress]);
 *   unavailable = Not sent. Core → Platform is the External Send's `fundFromAssetLockExternal`:
 *   the own address receives [amount] exactly, the fee is paid on top, the Platform-fee margin's
 *   remainder goes to another own Platform address, and an earlier lock still pending refuses it
 *   ([NotSentReason.PAYMENT_STILL_CONFIRMING]).
 *
 * Identity Shielded (MO-1269), the shielded account of the user's identity, through
 * [ShieldedBalanceService]'s Identity Shielded moves, which resolve the account the SDK proved
 * for the identity in this session themselves (never a guessed one; not proved = Not sent):
 * - Core → Identity Shielded: [ShieldedBalanceService.shieldFromWalletToIdentityShielded] of
 *   `amount + pool fee`, as Core → Shielded.
 * - Shielded ↔ Identity Shielded: [ShieldedBalanceService.transferBetweenOwnShieldedAccounts],
 *   a shielded transfer that never leaves the pool.
 * - Platform → Identity Shielded: [ShieldedBalanceService.shieldFromCreditsToIdentityShielded].
 * - Identity → Identity Shielded: [ShieldedBalanceService.shieldFromIdentityToIdentityShielded]
 *   from the user's own managed identity (fee metered by Rust: no estimate, no Max).
 * - Identity Shielded → Core / Platform / Identity: the Shielded source's routes from the
 *   identity account's notes, to the same own destinations (the unadvertised Core address, a
 *   held own Platform address, the user's own managed identity).
 *
 * Funds safety, in order, for every [transfer]: single-flight; positive amount; the pair matrix;
 * cutover committed and (for a shielded leg) the shielded flag, error-preserving; the wallet
 * captured at confirmation is the bound one; the own destination is resolved (fail closed);
 * the wallet is re-checked right before the write, which is pinned to it. Broadcast → Sent,
 * NotBroadcast → Not sent, Ambiguous or anything unclassified → may have gone through.
 *
 * Reset Wallet: the delegated routes hold the wallet-wipe barrier inside
 * [ExternalSendService.send]; the self routes this class submits itself (every route out of or
 * into a shielded balance) hold it here ([submitUnderWipeBarrier]), with the final wallet re-check inside the hold.
 */
@Singleton
class InternalTransferServiceImpl internal constructor(
    private val externalSendService: ExternalSendService,
    private val source: InternalTransferSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val retryDelayMs: (Long) -> Long = ::readRetryDelayMs,
    /**
     * The wallet-wipe barrier the self routes hold shared ([submitUnderWipeBarrier]): the app's
     * one [FundingSelectionLock], the one Reset Wallet raises. No default: a private lock is one
     * no wipe raises.
     */
    private val fundingSelection: FundingSelectionLock
) : InternalTransferService {

    @Inject
    constructor(
        externalSendService: ExternalSendService,
        sdkService: DashSdkService,
        sdkL1SendService: SdkL1SendService,
        shieldedBalanceService: ShieldedBalanceService,
        dashPayConfig: DashPayConfig,
        identityConfig: BlockchainIdentityConfig,
        walletData: WalletData,
        fundingSelection: FundingSelectionLock
    ) : this(
        externalSendService,
        DashSdkInternalTransferSource(
            sdkService, sdkL1SendService, shieldedBalanceService, dashPayConfig, identityConfig, walletData
        ),
        fundingSelection = fundingSelection
    )

    private val inFlight = AtomicBoolean(false)

    // ── Reads ─────────────────────────────────────────────────────────

    override fun observeBalance(balance: SendBalance): Flow<Dash?> =
        if (balance == SendBalance.IDENTITY_SHIELDED) {
            observeIdentityShieldedBalance()
        } else {
            externalSendService.observeBalance(balance)
        }

    /** Only a [IdentityShieldedBalance.Known] balance is an amount: None and Unknown are null, never zero. */
    private fun observeIdentityShieldedBalance(): Flow<Dash?> =
        source.observeIdentityShieldedBalance()
            .map<IdentityShieldedBalance, Dash?> { (it as? IdentityShieldedBalance.Known)?.balance }
            .retryReadErrors(null, retryDelayMs, logReadRetry("identity shielded balance", retryDelayMs))
            .distinctUntilChanged()

    override fun observeHasIdentity(): Flow<Boolean?> =
        source.observeOwnIdentityId()
            .map<String?, Boolean?> { it != null }
            .retryReadErrors(null, retryDelayMs, logReadRetry("identity record", retryDelayMs))
            .distinctUntilChanged()

    override fun observeShieldedEnabled(): Flow<Boolean?> =
        source.observeShieldedFlag()
            .map<Boolean?, Boolean?> { it == true }
            .retryReadErrors(null, retryDelayMs, logReadRetry("shielded flag", retryDelayMs))
            .distinctUntilChanged()

    override fun currentWalletIdOrNull(): String? = externalSendService.currentWalletIdOrNull()

    /**
     * Every supported pair's figure depends only on the pair, so the External Send's per-pair
     * estimate applies ([ExternalSendService.estimateFee]): Core → Shielded the shield
     * pool fee (on top), Core → Platform the L1 lock reserve plus the Platform-fee margin (on
     * top), Core → Identity the L1 lock reserve (on top), Platform → * and Identity → Core /
     * Platform the iOS wallet's approximate figures (Rust
     * meters the real fee at execution; Platform / Identity → Core add the asset unlock's Core
     * fee, withdrawn on top). Identity → Shielded is this class's own self route (no
     * External Send pair), so null here. Out of a shielded balance the flat single-note fee is not
     * what several notes cost: the confirmed plan carries the exact fee, and there is no estimate.
     */
    override suspend fun estimateFee(from: SendBalance, to: SendBalance): FeeEstimate? =
        if (from != to && !isShieldedBalance(from) && !isIdentitySelfShield(from, to)) {
            // Identity Shielded receives as Shielded does: the same flat pool fees ([asShieldedKind]).
            externalSendService.estimateFee(from, asShieldedKind(to))
        } else {
            null
        }

    /**
     * [ExternalSendService.maxSendable] for two different balances (null for metered pairs, and out
     * of a shielded balance, whose Max is its sweep plan's).
     */
    override suspend fun maxSendable(from: SendBalance, to: SendBalance): Dash? =
        if (from == to || isShieldedBalance(from) || isIdentitySelfShield(from, to)) {
            null
        } else {
            externalSendService.maxSendable(from, asShieldedKind(to))
        }

    /**
     * [ExternalSendService.coreTopUpRoute] for the user's own identity, the one a Core → Identity
     * transfer tops up. No own identity, or an unreadable record, is [CoreTopUpRoute.UNKNOWN] (the
     * transfer itself refuses both). The SDK's managed-identity check is the top-up's own: an
     * identity it does not manage reads UNKNOWN there too.
     */
    override suspend fun coreTopUpRoute(): CoreTopUpRoute {
        val own = withContext(ioDispatcher) {
            readOrNull("own identity") { Result.success(source.ownIdentityIdOrThrow()) }
        }
        val identityId = own?.getOrNull() ?: return CoreTopUpRoute.UNKNOWN
        return externalSendService.coreTopUpRoute(identityId)
    }

    /** Identity → Shielded or Identity Shielded: the Type 21 self-shield, its fee metered by Rust. */
    private fun isIdentitySelfShield(from: SendBalance, to: SendBalance): Boolean =
        from == SendBalance.IDENTITY && isShieldedBalance(to)

    // ── Transfer ──────────────────────────────────────────────────────

    override suspend fun transfer(
        from: SendBalance,
        to: SendBalance,
        amount: Dash,
        isMax: Boolean,
        expectedWalletIdHex: String?,
        plan: ShieldedSpendPlan.Planned?
    ): ExternalSendResult {
        if (!inFlight.compareAndSet(false, true)) {
            log.warn("internal transfer refused: another internal transfer is in progress")
            return ExternalSendResult.NotSent(NotSentReason.IN_PROGRESS)
        }
        return try {
            withContext(ioDispatcher) { transferInner(from, to, amount, isMax, expectedWalletIdHex, plan) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Every pre-submission step returns its own NotSent; an exception escaping here came
            // from a write path and may have submitted.
            log.error("internal transfer {} → {} failed unclassified; outcome unknown ({})", from, to, safeErrorSummary(e))
            ExternalSendResult.MayHaveGoneThrough
        } finally {
            inFlight.set(false)
        }
    }

    @Suppress("LongParameterList")
    private suspend fun transferInner(
        from: SendBalance,
        to: SendBalance,
        amount: Dash,
        isMax: Boolean,
        expectedWalletIdHex: String?,
        plan: ShieldedSpendPlan.Planned?
    ): ExternalSendResult {
        val pair = "$from → $to"
        if (!amount.isPositive) return notSent(pair, NotSentReason.GENERIC, "non-positive amount")
        if (from == to) return notSent(pair, NotSentReason.NOT_SUPPORTED, "same balance")

        // Engine ownership / flags, error-preserving.
        val committed = readOrNull("cutover state") { source.cutoverCommittedOrThrow() }
            ?: return notSent(pair, NotSentReason.GENERIC, "cutover state unreadable")
        if (!committed) return notSent(pair, NotSentReason.NOT_SUPPORTED, "cutover not committed")
        val shieldedEnabled = if (hasShieldedLeg(from, to)) {
            readOrNull("shielded flag") { source.shieldedEnabledOrThrow() }
                ?: return notSent(pair, NotSentReason.GENERIC, "shielded flag unreadable")
        } else {
            false
        }
        val ownIdentityId: String? = if (needsIdentity(from) || needsIdentity(to)) {
            val own = readOrNull("own identity") { Result.success(source.ownIdentityIdOrThrow()) }
                ?: return notSent(pair, NotSentReason.GENERIC, "identity record unreadable")
            own.getOrNull()
        } else {
            null
        }
        val support = internalTransferSupport(from, to, shieldedEnabled, hasIdentity = ownIdentityId != null)
        if (support != InternalTransferSupport.SUPPORTED) {
            return notSent(pair, NotSentReason.NOT_SUPPORTED, "pair not supported ($support)")
        }

        // The wallet the user confirmed with must be the one bound now.
        val walletIdHex = expectedWalletIdHex
            ?: return notSent(pair, NotSentReason.GENERIC, "no SDK wallet captured at confirmation")
        if (!stillBound(pair, walletIdHex)) return ExternalSendResult.NotSent(NotSentReason.GENERIC)

        val shieldedSource = shieldedPaySourceOf(from)
        if (shieldedSource != null) {
            return shieldedTransfer(pair, walletIdHex, shieldedSource, from, to, ownIdentityId, amount, plan)
        }
        if (to == SendBalance.IDENTITY_SHIELDED) {
            return transferIntoIdentityShielded(pair, walletIdHex, from, ownIdentityId, amount)
        }
        return when (to) {
            SendBalance.CORE -> {
                val address = unadvertisedCoreAddressOrNull(pair)
                    ?: return ExternalSendResult.NotSent(NotSentReason.GENERIC)
                delegate(pair, walletIdHex, from, SendDestination.Core(address), amount, isMax)
            }
            SendBalance.IDENTITY -> {
                // The stored id alone is not enough: the pinned wallet must manage it, or a
                // Platform top-up would fall through to the external top-up (and a restored,
                // not yet discovered identity is not this wallet's to credit as "own").
                when (val managed = managedOwnIdentity(pair, walletIdHex, ownIdentityId)) {
                    is ManagedIdentity.Refused -> managed.result
                    is ManagedIdentity.Managed ->
                        delegate(pair, walletIdHex, from, SendDestination.Identity(managed.base58), amount, isMax)
                }
            }
            SendBalance.PLATFORM -> toOwnPlatformAddress(pair, walletIdHex, from, amount, isMax)
            SendBalance.SHIELDED -> when (from) {
                SendBalance.CORE -> shieldFromOwnCore(pair, walletIdHex, amount)
                SendBalance.PLATFORM -> mapWrite(
                    pair,
                    submitUnderWipeBarrier(pair, walletIdHex) { mark ->
                        mark.submitting()
                        source.shieldFromCredits(amount, walletIdHex)
                    }
                )
                SendBalance.IDENTITY -> shieldFromOwnIdentity(pair, walletIdHex, ownIdentityId, amount)
                SendBalance.SHIELDED, SendBalance.IDENTITY_SHIELDED ->
                    notSent(pair, NotSentReason.NOT_SUPPORTED, "routed above")
            }
            SendBalance.IDENTITY_SHIELDED -> notSent(pair, NotSentReason.NOT_SUPPORTED, "routed above")
        }
    }

    /**
     * The wallet's own UNADVERTISED Core address, null when there is none: never the advertised
     * receive address (checklist 4.15), no fallback.
     */
    private fun unadvertisedCoreAddressOrNull(pair: String): String? = try {
        source.unadvertisedCoreAddress()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("internal transfer {}: no unadvertised Core address; not sent ({})", pair, safeErrorSummary(e))
        null
    }

    /**
     * Every pair out of a shielded balance, after the checks every transfer runs ([transferInner]):
     * exactly the confirmed [plan] ([spendShielded]) to the own destination. Refused with nothing
     * submitted without a plan, and with one that is not of this confirmation: made on another
     * wallet than the confirmed one, of another kind of spend than the pair's, or delivering
     * another amount than [amount]. [ShieldedBalanceService]'s moves resolve the paying account
     * themselves (Identity Shielded: the account the SDK proved for the identity).
     */
    @Suppress("LongParameterList")
    private suspend fun shieldedTransfer(
        pair: String,
        walletIdHex: String,
        shieldedSource: ShieldedPaySource,
        from: SendBalance,
        to: SendBalance,
        ownIdentityId: String?,
        amount: Dash,
        plan: ShieldedSpendPlan.Planned?
    ): ExternalSendResult {
        if (plan == null) return notSent(pair, NotSentReason.GENERIC, "no confirmed spend plan")
        if (!plan.walletIdHex.equals(walletIdHex, ignoreCase = true)) {
            return notSent(pair, NotSentReason.GENERIC, "the plan was made on another wallet")
        }
        if (plan.sdkPlan.kind != shieldedSpendKindFor(to) || creditsToDash(plan.recipientCredits) != amount) {
            return notSent(pair, NotSentReason.GENERIC, "the plan is not the confirmed transfer's")
        }
        // The pair's static protocol minimum, as the External Send's routes apply it.
        val minimum = minimumSendAmount(from, to)
        if (minimum != null && amount.isLessThan(minimum)) {
            return notSent(pair, NotSentReason.GENERIC, "below the minimum amount of the pair")
        }
        return when (to) {
            SendBalance.CORE -> {
                val address = unadvertisedCoreAddressOrNull(pair)
                    ?: return ExternalSendResult.NotSent(NotSentReason.GENERIC)
                spendShielded(pair, walletIdHex) { source.withdrawOwnShieldedToCore(shieldedSource, address, plan) }
            }
            SendBalance.PLATFORM -> spendShielded(pair, walletIdHex) {
                source.unshieldOwnShieldedToPlatform(shieldedSource, plan)
            }
            SendBalance.IDENTITY -> when (val managed = managedOwnIdentity(pair, walletIdHex, ownIdentityId)) {
                is ManagedIdentity.Refused -> managed.result
                is ManagedIdentity.Managed -> spendShielded(pair, walletIdHex) {
                    source.topUpIdentityFromOwnShielded(shieldedSource, managed.bytes, plan)
                }
            }
            SendBalance.SHIELDED, SendBalance.IDENTITY_SHIELDED -> spendShielded(pair, walletIdHex) {
                source.transferBetweenOwnShieldedAccounts(shieldedSource, plan)
            }
        }
    }

    /**
     * [write], the one attempt of the confirmed plan, under [submitUnderWipeBarrier]. Never run
     * again, whatever its outcome: another amount needs a new plan and a new confirmation.
     */
    private suspend fun spendShielded(
        pair: String,
        walletIdHex: String,
        write: suspend () -> SdkWriteResult<Unit>
    ): ExternalSendResult = mapWrite(
        pair,
        submitUnderWipeBarrier(pair, walletIdHex) { mark ->
            mark.submitting()
            write()
        }
    )

    /**
     * A transfer into Identity Shielded from a balance that is not shielded (MO-1269), after the
     * checks every transfer runs ([transferInner]). [ShieldedBalanceService]'s Identity Shielded
     * moves resolve the identity's proved account themselves.
     */
    private suspend fun transferIntoIdentityShielded(
        pair: String,
        walletIdHex: String,
        from: SendBalance,
        ownIdentityId: String?,
        amount: Dash
    ): ExternalSendResult = when (from) {
        SendBalance.CORE -> shieldFromOwnCore(
            pair,
            walletIdHex,
            amount,
            shield = { lock -> source.shieldFromWalletToIdentityShielded(lock, walletIdHex) },
            pending = ExternalSendResult.CompletesAutomaticallyToIdentityShielded
        )
        SendBalance.PLATFORM -> mapWrite(
            pair,
            submitUnderWipeBarrier(pair, walletIdHex) { mark ->
                mark.submitting()
                source.shieldFromCreditsToIdentityShielded(amount, walletIdHex)
            }
        )
        SendBalance.IDENTITY -> when (val managed = managedOwnIdentity(pair, walletIdHex, ownIdentityId)) {
            is ManagedIdentity.Refused -> managed.result
            is ManagedIdentity.Managed -> mapWrite(
                pair,
                submitUnderWipeBarrier(pair, walletIdHex) { mark ->
                    mark.submitting()
                    source.shieldFromIdentityToIdentityShielded(managed.bytes, amount, walletIdHex)
                }
            )
        }
        SendBalance.SHIELDED, SendBalance.IDENTITY_SHIELDED ->
            notSent(pair, NotSentReason.NOT_SUPPORTED, "routed above")
    }

    /**
     * An existing External Send route to the resolved own [destination], after a wallet re-check.
     * Not under [submitUnderWipeBarrier]: [ExternalSendService.send] takes the wipe barrier itself
     * around its write, with its own final wallet check inside it.
     */
    private suspend fun delegate(
        pair: String,
        walletIdHex: String,
        from: SendBalance,
        destination: SendDestination,
        amount: Dash,
        isMax: Boolean
    ): ExternalSendResult {
        if (!stillBound(pair, walletIdHex)) return ExternalSendResult.NotSent(NotSentReason.GENERIC)
        return externalSendService.send(from, destination, amount, isMax, walletIdHex)
    }

    /**
     * Core → Platform, Identity → Platform: [delegate] to an own Platform address held from
     * Receive ([InternalTransferSource.withHeldOwnPlatformAddress]) from the pick on, so a sync
     * marking the advertised row used while the send runs cannot move Receive onto it. The hold
     * is kept for the process whatever the outcome, Not sent included: Receive may have shown the
     * next row meanwhile, and a release would let a retry pick that row (see
     * [ShieldedBalanceService.withHeldOwnPlatformAddress]). For Core → Platform the funding's
     * durable record holds the same address once written; the two only add up.
     */
    private suspend fun toOwnPlatformAddress(
        pair: String,
        walletIdHex: String,
        from: SendBalance,
        amount: Dash,
        isMax: Boolean
    ): ExternalSendResult = source.withHeldOwnPlatformAddress(walletIdHex) { address ->
        if (address == null) {
            notSent(pair, NotSentReason.GENERIC, "own platform address unavailable")
        } else {
            delegate(pair, walletIdHex, from, SendDestination.Platform(address), amount, isMax)
        }
    }

    /**
     * Self-shield of `amount + pool fee`: the own shielded balance receives [amount]. [shield]
     * builds the lock: into Shielded by default, into Identity Shielded for that pair.
     */
    private suspend fun shieldFromOwnCore(
        pair: String,
        walletIdHex: String,
        amount: Dash,
        shield: suspend (lock: Dash) -> SdkWriteResult<ShieldFromWalletOutcome> = { lock ->
            source.shieldFromWallet(lock, walletIdHex)
        },
        /** What a lock out with its shield pending reports: the balance the sweep completes it into. */
        pending: ExternalSendResult = ExternalSendResult.CompletesAutomatically
    ): ExternalSendResult {
        val feeCredits = readOrNull("shield pool fee") { source.shieldedFeeCredits(ShieldedFeeKind.TRANSFER) }
            ?: return notSent(pair, NotSentReason.GENERIC, "shield pool fee unknown")
        val lock = try {
            Dash(Math.addExact(amount.duffs, shieldPoolFeeDuffs(feeCredits)))
        } catch (e: ArithmeticException) {
            return notSent(pair, NotSentReason.GENERIC, "amount out of range")
        }
        // The shield's own submission hold nests in this one and marks its submission point.
        val result = submitUnderWipeBarrier(pair, walletIdHex) { shield(lock) }
        return when (result) {
            is SdkWriteResult.Broadcast -> when (result.value) {
                ShieldFromWalletOutcome.COMPLETED -> ExternalSendResult.Sent(null)
                ShieldFromWalletOutcome.SHIELD_PENDING_RETRY -> {
                    log.warn("internal transfer {}: lock out, shield pending — the sweep completes it", pair)
                    pending
                }
            }
            else -> mapWrite(pair, result)
        }
    }

    /**
     * The Type 21 self-shield from the user's own identity: the SDK refuses the wallet's own
     * shielded address on the to-recipient Type 21, so this is not the External Send's route. As
     * that route, the identity must be one the confirmed wallet manages (it signs with its keys).
     */
    private suspend fun shieldFromOwnIdentity(
        pair: String,
        walletIdHex: String,
        ownIdentityId: String?,
        amount: Dash
    ): ExternalSendResult {
        val identityId = when (val managed = managedOwnIdentity(pair, walletIdHex, ownIdentityId)) {
            is ManagedIdentity.Refused -> return managed.result
            is ManagedIdentity.Managed -> managed.bytes
        }
        return mapWrite(
            pair,
            submitUnderWipeBarrier(pair, walletIdHex) { mark ->
                mark.submitting()
                source.shieldFromIdentity(identityId, amount, walletIdHex)
            }
        )
    }

    private sealed interface ManagedIdentity {
        class Managed(val base58: String, val bytes: ByteArray) : ManagedIdentity
        class Refused(val result: ExternalSendResult.NotSent) : ManagedIdentity
    }

    /**
     * The user's own identity, only when the pinned wallet [walletIdHex] manages it (not
     * watched-only): it signs a self-shield from it, and an internal top-up credits it as "own".
     * Absent, malformed or unreadable → Not sent; not managed → Not sent (not supported).
     */
    private suspend fun managedOwnIdentity(pair: String, walletIdHex: String, ownIdentityId: String?): ManagedIdentity {
        val id = ownIdentityId ?: return ManagedIdentity.Refused(notSent(pair, NotSentReason.GENERIC, "no own identity"))
        val bytes = decodeIdentityId(id)
            ?: return ManagedIdentity.Refused(notSent(pair, NotSentReason.GENERIC, "malformed own identity id"))
        val managed = readOrNull("managed identities") {
            source.managedIdentityIds(walletIdHex).any { it.contentEquals(bytes) }
        } ?: return ManagedIdentity.Refused(notSent(pair, NotSentReason.GENERIC, "managed identities unreadable"))
        if (!managed) {
            return ManagedIdentity.Refused(
                notSent(pair, NotSentReason.NOT_SUPPORTED, "own identity not managed by the SDK wallet")
            )
        }
        return ManagedIdentity.Managed(id, bytes)
    }

    private fun mapWrite(pair: String, result: SdkWriteResult<*>): ExternalSendResult = when (result) {
        is SdkWriteResult.Broadcast -> {
            log.info("internal transfer {}: sent", pair)
            ExternalSendResult.Sent(null)
        }
        is SdkWriteResult.NotBroadcast -> {
            val reason = notSentReasonFor(result)
            log.warn("internal transfer {}: not sent ({}; {})", pair, reason, safeErrorSummary(result.cause))
            ExternalSendResult.NotSent(reason)
        }
        is SdkWriteResult.Ambiguous -> {
            log.error("internal transfer {}: outcome unconfirmed — may have gone through; do NOT retry ({})", pair, safeErrorSummary(result.cause))
            ExternalSendResult.MayHaveGoneThrough
        }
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
        cancelled = { e, submitted -> wipeCancelledWriteResult("internal transfer $pair", null, e, submitted) }
    ) { mark ->
        if (!stillBound(pair, walletIdHex)) {
            SdkWriteResult.NotBroadcast("the bound wallet changed")
        } else {
            write(mark)
        }
    }

    /** Re-read the bound SDK wallet: it must still be [walletIdHex]. */
    private suspend fun stillBound(pair: String, walletIdHex: String): Boolean {
        val now = readOrNull("bound wallet") { source.boundWalletIdOrNull() }
        val same = now != null && now.equals(walletIdHex, ignoreCase = true)
        if (!same) log.warn("internal transfer {}: the bound SDK wallet changed before submission; not sent", pair)
        return same
    }

    private suspend fun <T : Any> readOrNull(what: String, read: suspend () -> T?): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("internal transfer: {} unreadable ({})", what, safeErrorSummary(e))
        null
    }

    private fun notSent(pair: String, reason: NotSentReason, why: String): ExternalSendResult.NotSent {
        log.info("internal transfer {}: not sent ({}: {})", pair, reason, why)
        return ExternalSendResult.NotSent(reason)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(InternalTransferServiceImpl::class.java)
    }
}
