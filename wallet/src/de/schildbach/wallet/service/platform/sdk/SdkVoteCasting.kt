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

import de.schildbach.wallet.service.platform.SystemContractIds
import org.bitcoinj.core.Base58
import org.bitcoinj.core.Sha256Hash
import org.dashfoundation.dashsdk.voting.VoteChoice
import org.dashj.platform.dpp.identifier.Identifier
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a masternode votes for in a contested-username poll: one contender, nobody (abstain), or
 * that the name be locked.
 *
 * Its text form ([encode], [decode]) is what the vote work carries in its input and output data:
 * `TowardsIdentity:<base58 identity id>`, `Abstain` or `Lock`. It is the text the legacy
 * `ResourceVoteChoice` wrote, so work queued by an earlier build still decodes.
 */
sealed interface UsernameVoteChoice {
    /** A vote for the contender [identityId] (base58). */
    data class TowardsIdentity(val identityId: String) : UsernameVoteChoice

    /** A vote for nobody. It replaces this masternode's earlier vote in the poll. */
    data object Abstain : UsernameVoteChoice

    /** A vote that nobody should get the name. */
    data object Lock : UsernameVoteChoice

    /** The text form; see the type's doc. */
    fun encode(): String = when (this) {
        is TowardsIdentity -> "$TOWARDS_IDENTITY$SEPARATOR$identityId"
        Abstain -> ABSTAIN
        Lock -> LOCK
    }

    companion object {
        private const val TOWARDS_IDENTITY = "TowardsIdentity"
        private const val ABSTAIN = "Abstain"
        private const val LOCK = "Lock"
        private const val SEPARATOR = ":"
        private const val IDENTITY_ID_SIZE = 32

        /**
         * The choice [text] stands for.
         *
         * @throws IllegalArgumentException when [text] is not a choice, or names a contender
         *   whose id is not a 32-byte base58 identity id. A vote is never cast on a guess.
         */
        fun decode(text: String): UsernameVoteChoice {
            val parts = text.split(SEPARATOR)
            return when {
                parts.size == 2 && parts[0] == TOWARDS_IDENTITY -> {
                    require(isIdentityId(parts[1])) { "invalid contender identity id in vote choice '$text'" }
                    TowardsIdentity(parts[1])
                }
                parts.size == 1 && parts[0] == ABSTAIN -> Abstain
                parts.size == 1 && parts[0] == LOCK -> Lock
                else -> throw IllegalArgumentException("invalid vote choice '$text'")
            }
        }

        private fun isIdentityId(base58: String): Boolean = try {
            Base58.decode(base58).size == IDENTITY_ID_SIZE
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * One vote the wallet tried to cast: [choice] on the poll for [normalizedLabel]. [error] is null
 * when Platform accepted the vote, and what the attempt threw otherwise.
 */
data class CastVoteResult(
    val normalizedLabel: String,
    val choice: UsernameVoteChoice,
    val error: Exception?
) {
    val accepted: Boolean get() = error == null
}

/**
 * Seam over the Kotlin SDK's masternode vote call
 * ([org.dashfoundation.dashsdk.voting.VoteCasting.castVote]), so [SdkVoteCasting] is testable on
 * the host JVM: the real call needs `libdash_sdk`.
 */
interface SdkVoteCastingSource {
    /** Brings the SDK up if it is not running. Throws when it cannot start. */
    suspend fun ensureStarted()

    /**
     * Casts one masternode vote on the DPNS contest `(contractId, "domain", "parentNameAndLabel",
     * ["dash", indexLabel])` and returns once Platform accepted it. Throws otherwise.
     *
     * @param indexLabel the name's normalized label as the FFI takes a text index value
     *   ([contestedIndexText]).
     * @param proTxHashWireOrder the masternode's 32-byte proTxHash in wire order, the reverse of
     *   the hex an explorer shows. The SDK reverses it again to derive the voter identity.
     * @param votingPrivateKey the masternode's 32-byte voting private key. The SDK signs with it
     *   and does not keep it.
     */
    suspend fun castVote(
        contractId: String,
        indexLabel: String,
        choice: UsernameVoteChoice,
        proTxHashWireOrder: ByteArray,
        votingPrivateKey: ByteArray
    )
}

/** Production [SdkVoteCastingSource]: boots the SDK on demand. */
internal class DashSdkVoteCastingSource(private val service: DashSdkService) : SdkVoteCastingSource {
    override suspend fun ensureStarted() = service.ensureStarted()

    override suspend fun castVote(
        contractId: String,
        indexLabel: String,
        choice: UsernameVoteChoice,
        proTxHashWireOrder: ByteArray,
        votingPrivateKey: ByteArray
    ) {
        service.ensureStarted()
        val sdk = checkNotNull(service.sdkOrNull()) { "SDK runtime missing after ensureStarted()" }
        val manager = checkNotNull(service.walletManagerOrNull()) { "SDK wallet manager missing after ensureStarted()" }
        manager.voteCasting.castVote(
            sdk = sdk,
            dataContractId = contractId,
            documentTypeName = SdkVoteCasting.DOCUMENT_TYPE,
            indexName = SdkVoteCasting.INDEX_NAME,
            indexValues = listOf(SdkVoteCasting.PARENT_DOMAIN, indexLabel),
            choice = when (choice) {
                is UsernameVoteChoice.TowardsIdentity -> VoteChoice.TowardsIdentity(choice.identityId)
                UsernameVoteChoice.Abstain -> VoteChoice.Abstain
                UsernameVoteChoice.Lock -> VoteChoice.Lock
            },
            proTxHash = proTxHashWireOrder,
            votingPrivateKey = votingPrivateKey,
            networkOrd = sdk.network.ffiValue
        )
    }
}

/**
 * Casts masternode votes on contested usernames through the Dash Platform Kotlin SDK. It is the
 * only writer of these votes: the SDK derives the voter identity and the signing key from the
 * masternode's proTxHash and voting private key, so the wallet neither fetches the voter identity
 * nor builds a signer.
 *
 * A vote is one attempt, and its failure is thrown as the SDK reports it.
 * [de.schildbach.wallet.ui.dashpay.work.voteFailureVerdict] reads its type, then its message:
 * Platform answers a repeated vote with "already present", so casting the same vote again after
 * an uncertain attempt is safe.
 */
@Singleton
class SdkVoteCasting internal constructor(
    private val source: SdkVoteCastingSource,
    private val dpnsContractId: () -> Identifier?
) {
    @Inject
    constructor(
        sdkService: DashSdkService,
        systemContractIds: SystemContractIds
    ) : this(
        source = DashSdkVoteCastingSource(sdkService),
        dpnsContractId = { systemContractIds.contractId(SystemContractIds.DPNS) }
    )

    /**
     * Brings the SDK up before a batch of votes. The lookup of the masternodes a voting key
     * controls reads the SDK's masternode list and does not start the SDK itself, so vote work
     * that resumes in a fresh process would otherwise find no masternode and fail for good.
     *
     * @throws Exception when the SDK cannot start; nothing was looked up or cast.
     */
    suspend fun ensureSdkStarted() = source.ensureStarted()

    /**
     * Casts [choice] on the poll for [normalizedLabel] as the masternode [proTxHash], signed with
     * its [votingPrivateKey]. Returns when Platform accepted the vote.
     *
     * [proTxHash] is the hash as dashj holds it and an explorer shows it. The SDK takes the wire
     * order, so its reversed bytes are passed: in the other order Platform looks for a voter
     * identity that does not exist and rejects every vote.
     *
     * @throws IllegalArgumentException for a key that is not 32 bytes, before anything is sent.
     * @throws IllegalStateException when the DPNS contract id is unknown on this network.
     */
    suspend fun castVote(
        normalizedLabel: String,
        choice: UsernameVoteChoice,
        proTxHash: Sha256Hash,
        votingPrivateKey: ByteArray
    ) {
        require(votingPrivateKey.size == VOTING_KEY_SIZE) {
            "the voting private key must be $VOTING_KEY_SIZE bytes, got ${votingPrivateKey.size}"
        }
        val contractId = checkNotNull(dpnsContractId()) { "DPNS contract id unavailable" }
        source.castVote(
            contractId = contractId.toString(),
            indexLabel = contestedIndexText(normalizedLabel),
            choice = choice,
            proTxHashWireOrder = proTxHash.reversedBytes,
            votingPrivateKey = votingPrivateKey
        )
    }

    companion object {
        internal const val DOCUMENT_TYPE = "domain"
        internal const val INDEX_NAME = "parentNameAndLabel"
        internal const val PARENT_DOMAIN = "dash"
        private const val VOTING_KEY_SIZE = 32
    }
}
