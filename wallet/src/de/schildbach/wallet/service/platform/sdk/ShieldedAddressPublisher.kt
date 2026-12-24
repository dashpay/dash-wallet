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
import de.schildbach.wallet.database.entity.BlockchainIdentityConfig
import de.schildbach.wallet.database.entity.BlockchainIdentityData
import de.schildbach.wallet.database.entity.DashPayProfile
import de.schildbach.wallet.database.entity.IdentityCreationState
import de.schildbach.wallet.database.entity.showsSecondaryUsername
import de.schildbach.wallet.payments.FundingSelectionLock
import de.schildbach.wallet.payments.SubmissionMark
import de.schildbach.wallet.service.platform.DashPayProfileWriteLock
import de.schildbach.wallet.service.platform.IdentityRepository
import de.schildbach.wallet.ui.dashpay.PlatformRepo
import de.schildbach.wallet.ui.dashpay.utils.DashPayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashj.platform.dashpay.UsernameStatus
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What one shielded address publish pass did (MO-1243). Never carries the address.
 */
sealed interface ShieldedAddressPublishOutcome {
    /** This (network, wallet, identity, address) was confirmed before: no network round trip. */
    data object AlreadyRecorded : ShieldedAddressPublishOutcome

    /** Platform already publishes this address: recorded without a write. */
    data object AlreadyPublished : ShieldedAddressPublishOutcome

    /** Written, read back from Platform, reconciled into the local profile and recorded. */
    data object Published : ShieldedAddressPublishOutcome

    /**
     * Nothing to do now, and nothing recorded: the shielded flag is off, there is no
     * registered identity with a confirmed username, the wallet / identity the pass was
     * scheduled for is no longer the current one, or the profile already publishes a
     * different shielded address (never replaced automatically; only the user changes it).
     */
    data class Skipped(val reason: String) : ShieldedAddressPublishOutcome

    /**
     * The network's DashPay contract cannot store a shielded address yet. Nothing written and
     * nothing recorded, so a later launch checks again.
     */
    data object NetworkUnsupported : ShieldedAddressPublishOutcome

    /**
     * Not done, may succeed later: a network failure, the shielded runtime not ready, a write
     * that provably submitted nothing, or one that may have executed ([mayHaveBeenWritten]).
     * The next pass reads the profile from Platform before it writes anything.
     */
    data class Retry(val reason: String, val mayHaveBeenWritten: Boolean) : ShieldedAddressPublishOutcome

    /**
     * AC2 seam: the identity lacks the credits to write its profile. Not retried in a loop
     * (the worker ends); a later launch tries once more, and a top-up-and-retry message can
     * read this outcome. Credit counts are null when the SDK did not report them.
     */
    data class InsufficientCredits(
        val requiredCredits: Long?,
        val availableCredits: Long?
    ) : ShieldedAddressPublishOutcome

    /**
     * Reset Wallet stopped the pass: refused at its wipe barrier before it wrote anything, or
     * cancelled by it while it ran ([mayHaveBeenWritten] when the write may have been submitted
     * by then). Nothing recorded, and never retried: the wallet it was for is being wiped.
     */
    data class WalletWiped(val mayHaveBeenWritten: Boolean) : ShieldedAddressPublishOutcome
}

/** The wallet, network and identity a publish is for; it names the unique work. */
data class ShieldedAddressPublishTarget(
    val network: String,
    val walletIdHex: String,
    val identityId: String
) {
    /** WorkManager unique work name: one chain per wallet, network and identity. */
    val uniqueWorkName: String get() = "PublishShieldedAddress:$network:$walletIdHex:$identityId"
}

/**
 * The persisted success record ([DashPayConfig.SHIELDED_ADDRESS_PUBLISHED]): the target and a
 * SHA-256 of the address, so the address itself is never stored outside the SDK.
 */
internal object ShieldedAddressPublishRecord {
    fun key(target: ShieldedAddressPublishTarget, address: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(address)
        val hash = digest.joinToString("") { "%02x".format(it) }
        return "v1|${target.network}|${target.walletIdHex}|${target.identityId}|$hash"
    }
}

/**
 * Whether [t] says the identity cannot pay for the profile write, read only when the
 * submission is NOT unconfirmed: the SDK's typed `InsufficientIdentityCredits` anywhere in the
 * cause chain, or Platform's consensus verdict `BalanceIsNotEnoughError` (30000) /
 * `IdentityInsufficientBalanceError` (40210). Null for every other failure.
 */
internal fun insufficientCreditsOf(t: Throwable?): ShieldedAddressPublishOutcome.InsufficientCredits? {
    if (t == null || isSubmissionOutcomeUnconfirmed(t)) return null
    var cause: Throwable? = t
    var hops = 0
    while (cause != null && hops++ < 8) {
        if (cause is DashSdkError.PlatformWallet.InsufficientIdentityCredits) {
            return ShieldedAddressPublishOutcome.InsufficientCredits(
                requiredCredits = cause.requiredCredits.toLongOrNull(),
                availableCredits = cause.availableCredits.toLongOrNull()
            )
        }
        if (cause is DashSdkError && cause.consensusError?.code in INSUFFICIENT_BALANCE_CONSENSUS_CODES) {
            return ShieldedAddressPublishOutcome.InsufficientCredits(null, null)
        }
        cause = cause.cause
    }
    return null
}

private fun ULong.toLongOrNull(): Long? = if (this <= Long.MAX_VALUE.toULong()) toLong() else null

/**
 * [SdkWriteResult.NotBroadcast.reason] for the publish's logged outcome: without the SDK's own
 * message, which [classifyBroadcastFailure] puts into some reasons and which can name the
 * identity or its address.
 */
private fun SdkWriteResult.NotBroadcast.loggableReason(): String =
    generateSequence(cause) { it.cause }
        .take(8)
        .mapNotNull { it.message?.takeIf(String::isNotBlank) }
        .fold(reason) { text, message -> text.replace(message, "message not logged") }

/** rs-dpp `BalanceIsNotEnoughError` (fee) and `IdentityInsufficientBalanceError` (state). */
private val INSUFFICIENT_BALANCE_CONSENSUS_CODES = setOf(30000, 40210)

/**
 * The username the identity owns now, as [BlockchainIdentityData.hasUsername] and
 * [BlockchainIdentityData.activeUsername] decide:
 * - the primary name, once its creation reached [IdentityCreationState.DONE]; or
 * - the instant secondary name, while the contested primary name is still in its vote
 *   ([IdentityCreationState.VOTING]) and the secondary one is CONFIRMED ([showsSecondaryUsername]).
 *
 * Null when it has none (a contested name in its vote is not owned yet), or a blank one. An
 * unknown creation state or secondary status throws: unknown is not "none".
 */
private fun ownedUsername(
    state: String?,
    username: String?,
    usernameSecondary: String?,
    usernameSecondaryStatus: String?
): String? {
    val creation = IdentityCreationState.valueOf(state ?: IdentityCreationState.NONE.name)
    val secondaryStatus = usernameSecondaryStatus?.let { UsernameStatus.valueOf(it) }
    val name = when {
        creation >= IdentityCreationState.DONE -> username
        showsSecondaryUsername(creation, usernameSecondary, secondaryStatus) -> usernameSecondary
        else -> null
    }
    return name?.takeIf { it.isNotBlank() }
}

/** [ownedUsername] of the stored identity record, error-preserving: throws when unreadable. */
private suspend fun BlockchainIdentityConfig.ownedUsernameOrThrow(): String? = ownedUsername(
    getPreservingErrors(BlockchainIdentityConfig.CREATION_STATE),
    getPreservingErrors(BlockchainIdentityConfig.USERNAME),
    getPreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY),
    getPreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY_REGISTRATION_STATUS)
)

/**
 * The registered identity whose profile carries the shielded address: the stored identity id,
 * when the identity has a usable username ([ownedUsername]). Null otherwise. An unknown creation
 * state or secondary status throws: unknown is not "none".
 */
internal fun publishableIdentity(
    id: String?,
    state: String?,
    username: String?,
    usernameSecondary: String? = null,
    usernameSecondaryStatus: String? = null
): String? {
    val name = ownedUsername(state, username, usernameSecondary, usernameSecondaryStatus)
    return id?.takeIf { it.isNotBlank() && name != null }
}

/** [publishableIdentity] of the stored identity record, error-preserving: throws when unreadable. */
internal suspend fun BlockchainIdentityConfig.publishableIdentityOrThrow(): String? = publishableIdentity(
    getPreservingErrors(BlockchainIdentityConfig.IDENTITY_ID),
    getPreservingErrors(BlockchainIdentityConfig.CREATION_STATE),
    getPreservingErrors(BlockchainIdentityConfig.USERNAME),
    getPreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY),
    getPreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY_REGISTRATION_STATUS)
)

/** [publishableIdentity] of the stored identity record, live and error-preserving. */
internal fun BlockchainIdentityConfig.observePublishableIdentity(): Flow<String?> = combine(
    observePreservingErrors(BlockchainIdentityConfig.IDENTITY_ID),
    observePreservingErrors(BlockchainIdentityConfig.CREATION_STATE),
    observePreservingErrors(BlockchainIdentityConfig.USERNAME),
    observePreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY),
    observePreservingErrors(BlockchainIdentityConfig.USERNAME_SECONDARY_REGISTRATION_STATUS)
) { id, state, username, secondary, secondaryStatus ->
    publishableIdentity(id, state, username, secondary, secondaryStatus)
}.distinctUntilChanged()

/**
 * Seam over everything [ShieldedAddressPublisher] reads and writes, so its decisions are
 * host-JVM testable. Every method throws when it cannot answer; none turns a failure into
 * "absent", "unsupported" or "not recorded" except [recordedKey], whose failure the publisher
 * reads as "not recorded" (it then asks Platform).
 */
interface ShieldedAddressPublishSource {
    /** The network the record and the work name are scoped to. */
    val network: String

    /** `USE_KOTLIN_SDK_SHIELDED`; throws when unreadable. */
    suspend fun shieldedEnabled(): Boolean

    /** [publishableIdentity] of the stored record; throws when unreadable. */
    suspend fun publishableIdentityId(): String?

    /** The SDK wallet the app's seed is bound to now; null when not exactly one is bound. */
    suspend fun boundWalletIdHex(): String?

    /** The identity's prepared address on the bound wallet; null when the runtime is not ready. */
    suspend fun prepareAddress(identityId: String): PreparedIdentityShieldedAddress?

    /** `Dashpay.paymentAddressSupport().shielded` of [walletIdHex]'s connected network. */
    suspend fun shieldedAddressSupported(walletIdHex: String): Boolean

    /** The identity's profile on Platform now; null only when it has none. */
    suspend fun readProfile(identityId: String): OwnProfileRead?

    /**
     * The one profile writer ([SdkDashPayWrites.publishShieldedAddress]): sets the shielded
     * address and nothing else.
     */
    suspend fun writeProfile(
        identityId: String,
        doCreate: Boolean,
        address: ByteArray
    ): SdkWriteResult<String?>

    /** Store [profile], as read from Platform, as the local `dashpay_profile` row. */
    suspend fun reconcileLocal(identityId: String, profile: OwnProfileRead)

    suspend fun recordedKey(): String?

    suspend fun record(key: String)
}

/** Production [ShieldedAddressPublishSource]. */
internal class DashSdkShieldedAddressPublishSource(
    private val dashPayConfig: DashPayConfig,
    private val identityConfig: BlockchainIdentityConfig,
    private val shieldedBalanceService: ShieldedBalanceService,
    private val sdkService: DashSdkService,
    private val sdkProfileQueries: SdkProfileQueries,
    private val sdkDashPayWrites: SdkDashPayWrites,
    private val identityRepository: IdentityRepository,
    private val platformRepo: PlatformRepo
) : ShieldedAddressPublishSource {
    override val network: String = Constants.NETWORK_PARAMETERS.id

    override suspend fun shieldedEnabled(): Boolean = dashPayConfig.shieldedEnabledOrThrow()

    override suspend fun publishableIdentityId(): String? = identityConfig.publishableIdentityOrThrow()

    override suspend fun boundWalletIdHex(): String? =
        sdkService.startedWalletManager().wallets.value.keys.singleOrNull()

    override suspend fun prepareAddress(identityId: String): PreparedIdentityShieldedAddress? =
        shieldedBalanceService.prepareIdentityShieldedAddress(identityId)

    override suspend fun shieldedAddressSupported(walletIdHex: String): Boolean {
        val wallet = checkNotNull(sdkService.startedWalletManager().wallets.value[walletIdHex]) {
            "SDK wallet not loaded"
        }
        return wallet.dashpay.paymentAddressSupport().shielded
    }

    override suspend fun readProfile(identityId: String): OwnProfileRead? =
        sdkProfileQueries.currentOwnProfile(identityId)

    override suspend fun writeProfile(
        identityId: String,
        doCreate: Boolean,
        address: ByteArray
    ): SdkWriteResult<String?> = sdkDashPayWrites.publishShieldedAddress(
        ownUserId = identityId,
        doCreate = doCreate,
        shieldedAddress = address
    )

    override suspend fun reconcileLocal(identityId: String, profile: OwnProfileRead) {
        // The username is local-only (not on the profile document): keep the label the row
        // already holds, else the name the identity owns now (never a contested one in its vote).
        val username = identityRepository.getLocalUserProfile()
            ?.takeIf { it.userId == identityId }
            ?.username
            ?.takeIf { it.isNotEmpty() }
            ?: identityConfig.ownedUsernameOrThrow()
            ?: ""
        platformRepo.updateDashPayProfile(DashPayProfile.fromDocument(profile.document, username))
    }

    override suspend fun recordedKey(): String? =
        dashPayConfig.getPreservingErrors(DashPayConfig.SHIELDED_ADDRESS_PUBLISHED)

    override suspend fun record(key: String) {
        dashPayConfig.set(DashPayConfig.SHIELDED_ADDRESS_PUBLISHED, key)
    }
}

/**
 * Publishes the user's identity shielded address on their DashPay profile, in the
 * background, with nothing for the user to do (MO-1243 AC1):
 *
 * 1. the identity's prepared address (`prepareShieldedIdentityAddress`, the same proof the
 *    Identity Shielded balance runs);
 * 2. a recorded success for the same (network, wallet, identity, address) ends here;
 * 3. the network must support the field (`paymentAddressSupport().shielded`), else nothing
 *    is written or recorded;
 * 4. under [DashPayProfileWriteLock] (shared with Edit Profile), then a shared hold of the
 *    wallet wipe barrier ([FundingSelectionLock.withSharedSubmission]): check again that the
 *    flag is on and the wallet and identity are still the ones the pass is for (it may have
 *    waited for the lock), then read the profile from Platform; the same address already there
 *    is recorded without a write; a different address already there is left as it is (as on
 *    iOS, the automatic publish never replaces one: it may be another device's, or one the user
 *    chose), [ShieldedAddressPublishOutcome.Skipped] with nothing written or recorded;
 *    otherwise (no profile, or one without a shielded address) one write sets it (creating the
 *    profile when there is none) and sends no other field, so the SDK keeps the document's
 *    current displayName / publicMessage / avatar, even one another device wrote after the read;
 * 5. read it back from Platform: only a profile that publishes this address is success. The
 *    local profile row is reconciled from that read (a created profile gets its createdAt, so
 *    a later Edit Profile updates instead of creating), then the success is recorded. A
 *    read-back that shows a different address (another device wrote one after the read) is
 *    the same skip: left as it is, nothing recorded, not retried.
 *
 * Every pass starts from a fresh Platform read, so a pass after an ambiguous write re-reads
 * before it writes again, and skips if the profile then publishes a different address. A
 * skipped pass records nothing, so each later trigger (a launch, a wallet reload) costs one
 * Platform read and skips again until the profile has no shielded address or this one.
 * Fails closed: an unreadable flag, identity record, profile or support answer is
 * [ShieldedAddressPublishOutcome.Retry], never success.
 *
 * Reset Wallet: a pass does not start once the wipe barrier is up, and the wipe waits for a
 * pass under way (it cancels it, then drains it) before it tears anything down. A pass the
 * wipe refused or cancelled is [ShieldedAddressPublishOutcome.WalletWiped]: nothing recorded,
 * not retried.
 *
 * Lock order: [DashPayProfileWriteLock] first, then the shared hold of [FundingSelectionLock].
 * Edit Profile takes only the profile lock, and a shared hold never waits for another shared
 * hold, so neither writer can wait for the other in a cycle; the wipe takes neither lock while
 * it drains, cancels the hold, and a pass waiting for the profile lock is refused at the
 * barrier once it gets it.
 */
@Singleton
class ShieldedAddressPublisher internal constructor(
    private val source: ShieldedAddressPublishSource,
    private val profileWriteLock: DashPayProfileWriteLock,
    private val fundingSelection: FundingSelectionLock
) {
    @Inject
    constructor(
        dashPayConfig: DashPayConfig,
        identityConfig: BlockchainIdentityConfig,
        shieldedBalanceService: ShieldedBalanceService,
        sdkService: DashSdkService,
        sdkProfileQueries: SdkProfileQueries,
        sdkDashPayWrites: SdkDashPayWrites,
        identityRepository: IdentityRepository,
        platformRepo: PlatformRepo,
        profileWriteLock: DashPayProfileWriteLock,
        fundingSelection: FundingSelectionLock
    ) : this(
        DashSdkShieldedAddressPublishSource(
            dashPayConfig,
            identityConfig,
            shieldedBalanceService,
            sdkService,
            sdkProfileQueries,
            sdkDashPayWrites,
            identityRepository,
            platformRepo
        ),
        profileWriteLock,
        fundingSelection
    )

    /**
     * One publish pass. [expected] is the target the pass was scheduled for: a pass whose
     * current wallet or identity differs from it is skipped (the new one has its own work).
     */
    suspend fun publish(expected: ShieldedAddressPublishTarget? = null): ShieldedAddressPublishOutcome {
        val outcome = try {
            publishInner(expected)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("shielded address publish failed; will retry ({})", safeErrorSummary(t))
            ShieldedAddressPublishOutcome.Retry("failed: ${t.javaClass.simpleName}", mayHaveBeenWritten = false)
        }
        when (outcome) {
            is ShieldedAddressPublishOutcome.InsufficientCredits -> log.warn(
                "shielded address publish: the identity lacks the credits to write its profile " +
                    "(required={}, available={}); not retried until the next launch",
                outcome.requiredCredits,
                outcome.availableCredits
            )
            else -> log.info("shielded address publish: {}", outcome)
        }
        return outcome
    }

    private suspend fun publishInner(expected: ShieldedAddressPublishTarget?): ShieldedAddressPublishOutcome {
        // A pass never starts for a wallet that Reset Wallet is wiping.
        if (fundingSelection.isWipeBarrierRaised) {
            return ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = false)
        }
        if (!source.shieldedEnabled()) return ShieldedAddressPublishOutcome.Skipped("shielded flag off")
        val identityId = source.publishableIdentityId()
            ?: return ShieldedAddressPublishOutcome.Skipped("no registered identity with a confirmed username")
        if (expected != null && expected.identityId != identityId) {
            return ShieldedAddressPublishOutcome.Skipped("identity switched")
        }
        val prepared = source.prepareAddress(identityId)
            ?: return ShieldedAddressPublishOutcome.Retry("shielded runtime not ready", mayHaveBeenWritten = false)
        val target = ShieldedAddressPublishTarget(source.network, prepared.walletIdHex, identityId)
        if (expected != null && expected != target) {
            return ShieldedAddressPublishOutcome.Skipped("wallet or network switched")
        }
        val address = prepared.address
        val recordKey = ShieldedAddressPublishRecord.key(target, address)
        val recorded = try {
            source.recordedKey()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("shielded address publish record unreadable; asking Platform ({})", safeErrorSummary(t))
            null
        }
        if (recorded == recordKey) return ShieldedAddressPublishOutcome.AlreadyRecorded

        if (!source.shieldedAddressSupported(target.walletIdHex)) {
            return ShieldedAddressPublishOutcome.NetworkUnsupported
        }

        return profileWriteLock.withLock {
            fundingSelection.withSharedSubmission(
                refused = { ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = false) },
                cancelled = { _, submitted -> ShieldedAddressPublishOutcome.WalletWiped(mayHaveBeenWritten = submitted) }
            ) { mark ->
                revalidate(target) ?: publishLocked(target.identityId, address, recordKey, mark)
            }
        }
    }

    /**
     * Null when [target] is still the current wallet, network and identity with the flag on;
     * the skip otherwise. Run under both locks: the pass may have waited for the profile lock.
     *
     * No single bound wallet right now (null: none, e.g. while a wallet recreate waits for its
     * rebind, or more than one) is unknown, not a switch: [ShieldedAddressPublishOutcome.Retry],
     * so the publish is not lost until the next launch. Only another bound wallet is a switch.
     */
    private suspend fun revalidate(target: ShieldedAddressPublishTarget): ShieldedAddressPublishOutcome? {
        if (!source.shieldedEnabled()) return ShieldedAddressPublishOutcome.Skipped("shielded flag off")
        if (source.publishableIdentityId() != target.identityId) {
            return ShieldedAddressPublishOutcome.Skipped("identity switched")
        }
        if (source.network != target.network) return ShieldedAddressPublishOutcome.Skipped("wallet or network switched")
        val bound = source.boundWalletIdHex()
            ?: return ShieldedAddressPublishOutcome.Retry(REASON_NO_WALLET_BOUND, mayHaveBeenWritten = false)
        return if (bound != target.walletIdHex) {
            ShieldedAddressPublishOutcome.Skipped("wallet or network switched")
        } else {
            null
        }
    }

    private suspend fun publishLocked(
        identityId: String,
        address: ByteArray,
        recordKey: String,
        mark: SubmissionMark
    ): ShieldedAddressPublishOutcome {
        val current = source.readProfile(identityId)
        if (current != null && current.shieldedAddress?.contentEquals(address) == true) {
            source.reconcileLocal(identityId, current)
            recordSuccess(recordKey)
            return ShieldedAddressPublishOutcome.AlreadyPublished
        }
        // Never replace a different address automatically (iOS does not either): leave it.
        if (current?.shieldedAddress != null) return differentAddressSkip()
        mark.submitting()
        // Only the shielded address: the other fields are not sent, so a change another device
        // made after the read above stays (the SDK overlays only the fields that are set).
        val written = source.writeProfile(
            identityId = identityId,
            doCreate = current == null,
            address = address
        )
        when (written) {
            is SdkWriteResult.Broadcast -> Unit
            is SdkWriteResult.NotBroadcast -> return insufficientCreditsOf(written.cause)
                ?: ShieldedAddressPublishOutcome.Retry("not submitted: ${written.loggableReason()}", mayHaveBeenWritten = false)
            is SdkWriteResult.Ambiguous -> return insufficientCreditsOf(written.cause)
                ?: ShieldedAddressPublishOutcome.Retry("outcome unknown", mayHaveBeenWritten = true)
        }

        val verified = try {
            source.readProfile(identityId)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn("could not read the profile back after the write ({})", safeErrorSummary(t))
            return ShieldedAddressPublishOutcome.Retry("written, read-back failed", mayHaveBeenWritten = true)
        }
        val verifiedAddress = verified?.shieldedAddress
        // Another device published a different address after the read: leave it, as above.
        if (verifiedAddress != null && !verifiedAddress.contentEquals(address)) return differentAddressSkip()
        if (verified == null || verifiedAddress == null) {
            return ShieldedAddressPublishOutcome.Retry(
                "written, but Platform does not show the address yet",
                mayHaveBeenWritten = true
            )
        }
        source.reconcileLocal(identityId, verified)
        recordSuccess(recordKey)
        return ShieldedAddressPublishOutcome.Published
    }

    /** Nothing recorded and no (further) write: a different shielded address on the profile stays. */
    private fun differentAddressSkip() = ShieldedAddressPublishOutcome.Skipped(SKIPPED_DIFFERENT_ADDRESS)

    /** A lost record only costs the next launch one Platform read. */
    private suspend fun recordSuccess(recordKey: String) {
        try {
            source.record(recordKey)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            log.warn(
                "could not record the shielded address publish; the next launch re-checks Platform ({})",
                safeErrorSummary(t)
            )
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(ShieldedAddressPublisher::class.java)

        internal const val REASON_NO_WALLET_BOUND = "no wallet bound"
        internal const val SKIPPED_DIFFERENT_ADDRESS = "the profile publishes a different shielded address"
    }
}
