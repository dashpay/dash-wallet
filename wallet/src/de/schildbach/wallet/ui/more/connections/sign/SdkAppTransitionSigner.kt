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

package de.schildbach.wallet.ui.more.connections.sign

import de.schildbach.wallet.service.platform.sdk.DashSdkService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.bitcoinj.core.Base58
import org.dashfoundation.dashsdk.errors.DashSdkError
import org.dashfoundation.dashsdk.identity.AppTransitionOutcome
import org.dashfoundation.dashsdk.identity.AppTransitionReview
import org.dashfoundation.dashsdk.identity.ContractBounds
import org.dashfoundation.dashsdk.identity.IdentityPubkey
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel
import org.dashfoundation.dashsdk.identity.StateTransitionParser
import org.dashfoundation.dashsdk.persistence.entities.PublicKeyEntity
import org.dashfoundation.dashsdk.wallet.PlatformWalletManager
import org.json.JSONArray
import org.slf4j.LoggerFactory
import java.util.Base64
import javax.inject.Inject
import org.dashfoundation.dashsdk.identity.AppTransitionException as SdkException

/** [AppTransitionSigner] over the Kotlin SDK's `PlatformWalletManager.appTransitions`. */
class SdkAppTransitionSigner @Inject constructor(
    private val service: DashSdkService
) : AppTransitionSigner {
    private companion object {
        private val log = LoggerFactory.getLogger(SdkAppTransitionSigner::class.java)
    }

    override suspend fun review(transition: ByteArray): TransitionReview = refusing(transition) {
        withWallet { manager, handle ->
            val review = manager.appTransitions.review(handle, transition)
            TransitionReview(
                identityId = Base58.encode(review.ownerId),
                transition = review.summary,
                hash = review.transitionHash,
                key = ReviewedKey(
                    review.signingKey.id,
                    review.signingKey.purpose,
                    review.signingKey.securityLevel,
                    review.signingKey.keyType
                ),
                disabledKeys = disabledKeys(manager, handle, review)
            )
        }
    }

    override suspend fun sign(transition: ByteArray, reviewed: TransitionReview): SignedTransition =
        refusing(transition) {
            withWallet { manager, handle ->
                val signed = manager.appTransitions.sign(handle, transition, reviewed.key.id, reviewed.hash)
                SignedTransition(signed.signedBytes, signed.transactionId.toHex())
            }
        }

    override suspend fun submit(signedBytes: ByteArray, mayHaveBeenSent: Boolean): SubmitOutcome {
        // Only up to and including the SDK's own error does a failure mean that nothing was sent;
        // anything else is left to the caller, which treats it as pending.
        val (manager, handle) = try {
            wallet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("dashpay sign: no wallet to submit with: {}", e.javaClass.simpleName)
            return SubmitOutcome.NotSent
        }
        val outcome = outcomeOf { manager.appTransitions.submit(handle, signedBytes, mayHaveBeenSent) }
        if (outcome == SubmitOutcome.Confirmed) refreshUpdatedIdentity(manager, handle, signedBytes)
        return outcome
    }

    /** Every key the review disables, from the wallet's copy of the identity, or a failure. */
    private suspend fun disabledKeys(
        manager: PlatformWalletManager,
        handle: Long,
        review: AppTransitionReview
    ): List<IdentityPubkey> {
        val ids = (review.summary.kind as? ParsedStateTransitionKind.IdentityUpdate)?.disablePublicKeyIds.orEmpty()
        if (ids.isEmpty()) return emptyList()
        storedKeys(review.ownerId, ids)?.let { return it }
        manager.identityUpdates.refreshIdentity(handle, review.ownerId)
        return checkNotNull(storedKeys(review.ownerId, ids)) { "The identity has no such key" }
    }

    /** The keys [ids], or null when one of them is not known here. */
    private suspend fun storedKeys(identityId: ByteArray, ids: List<Int>): List<IdentityPubkey>? {
        val dao = checkNotNull(service.databaseOrNull()) { "No SDK database" }.publicKeyDao()
        val keys = dao.getByIdentityId(Base58.encode(identityId)).associateBy { it.keyId }
        return ids.map { id -> keys[id]?.let(::storedKey) ?: return null }
    }

    /** The wallet's own copy of an identity follows a confirmed key change. Never changes the outcome. */
    private suspend fun refreshUpdatedIdentity(manager: PlatformWalletManager, handle: Long, signedBytes: ByteArray) {
        try {
            val kind = StateTransitionParser.parse(signedBytes).kind
            if (kind is ParsedStateTransitionKind.IdentityUpdate) {
                manager.identityUpdates.refreshIdentity(handle, kind.identityId)
            }
        } catch (e: Exception) {
            // A cancellation from inside the SDK is a failed refresh; only our own ends the work.
            currentCoroutineContext().ensureActive()
            log.warn("dashpay sign: could not refresh the updated identity: {}", e.javaClass.simpleName)
        }
    }

    private suspend fun <T> withWallet(block: suspend (PlatformWalletManager, Long) -> T): T {
        val (manager, handle) = wallet()
        return block(manager, handle)
    }

    private suspend fun wallet(): Pair<PlatformWalletManager, Long> {
        service.ensureStarted()
        val manager = checkNotNull(service.walletManagerOrNull()) { "No SDK wallet manager" }
        // One app wallet; more than one entry is a leftover of a reset wallet.
        val wallet = checkNotNull(manager.wallets.value.values.singleOrNull()) { "No single bound SDK wallet" }
        return manager to wallet.handle
    }

    private suspend fun <T> refusing(transition: ByteArray, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw refusalOf(e) { ownerOrNull(transition) }
    }

    private fun ownerOrNull(transition: ByteArray): String? = try {
        StateTransitionParser.parse(transition).ownerId?.let(Base58::encode)
    } catch (e: Exception) {
        null
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}

private const val BOUNDS_GROUP = 3

/** The key a row of the SDK's store describes, or null when any of it is unknown or damaged. */
internal fun storedKey(row: PublicKeyEntity): IdentityPubkey? {
    val boundsId = row.contractBoundsData?.let { json ->
        try {
            Base64.getDecoder().decode(JSONArray(String(json)).getString(0)).takeIf { it.size == 32 } ?: return null
        } catch (e: Exception) {
            return null
        }
    }
    val documentType = row.contractBoundsDocumentTypeName?.takeIf { it.isNotEmpty() }
    return IdentityPubkey(
        keyId = row.keyId,
        keyType = KeyType.entries.firstOrNull { it.ffiValue.toString() == row.keyType } ?: return null,
        purpose = KeyPurpose.entries.firstOrNull { it.ffiValue.toString() == row.purpose } ?: return null,
        securityLevel = SecurityLevel.entries.firstOrNull { it.ffiValue.toString() == row.securityLevel }
            ?: return null,
        pubkeyBytes = row.publicKeyData,
        readOnly = row.readOnly,
        contractBounds = when {
            boundsId == null -> null
            row.contractBoundsKind == BOUNDS_GROUP -> ContractBounds.ContractGroup(boundsId)
            documentType != null -> ContractBounds.SingleContractDocumentType(boundsId, documentType)
            else -> ContractBounds.SingleContract(boundsId)
        },
        totalBudget = row.totalBudget,
        expiresAt = row.expiresAt
    )
}

/** The SDK promises that nothing was sent only for its own error; anything else thrown says nothing. */
internal suspend fun outcomeOf(submit: suspend () -> AppTransitionOutcome): SubmitOutcome {
    val outcome = try {
        submit()
    } catch (e: DashSdkError) {
        return SubmitOutcome.NotSent
    }
    return when (outcome) {
        AppTransitionOutcome.Confirmed -> SubmitOutcome.Confirmed
        AppTransitionOutcome.Pending -> SubmitOutcome.Pending
        AppTransitionOutcome.NotSent -> SubmitOutcome.NotSent
        AppTransitionOutcome.Stale -> SubmitOutcome.Stale
        AppTransitionOutcome.InsufficientCredits -> SubmitOutcome.InsufficientCredits
        is AppTransitionOutcome.Rejected -> SubmitOutcome.Rejected(outcome.message)
    }
}

/** What a failed review or signature means. [owner] reads the identity the transition names. */
internal fun refusalOf(error: Exception, owner: () -> String?): AppTransitionException = when (error) {
    is SdkException.Unsupported -> AppTransitionException.Unsupported(error)
    is SdkException.Invalid -> AppTransitionException.Invalid(error)
    is SdkException.NotHeld -> AppTransitionException.NotHeld(Base58.encode(error.ownerId), error)
    is SdkException.NoEligibleKey -> AppTransitionException.NoEligibleKey(owner(), error)
    is SdkException.KeyChanged -> AppTransitionException.KeyChanged(error)
    is SdkException.SigningFailed -> AppTransitionException.SigningFailed(error)
    else -> AppTransitionException.Unavailable(error)
}
