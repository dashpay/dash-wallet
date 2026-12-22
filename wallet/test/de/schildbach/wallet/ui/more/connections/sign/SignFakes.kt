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

import de.schildbach.wallet.ui.more.connections.protocol.DashConnectNetwork
import org.dashfoundation.dashsdk.identity.KeyPurpose
import org.dashfoundation.dashsdk.identity.KeyType
import org.dashfoundation.dashsdk.identity.ParsedStateTransition
import org.dashfoundation.dashsdk.identity.ParsedStateTransitionKind
import org.dashfoundation.dashsdk.identity.SecurityLevel

internal val TRANSITION = byteArrayOf(1, 2, 3)
internal val SIGNED_BYTES = byteArrayOf(1, 2, 3, 4)
internal const val PROCESS = "another run"
internal const val TX_ID = "a8c688dd1dbec19609467b54b041ee8f6f32fc47968fab346d630273c7bdde9e"
internal const val OWNER = "2GbdAouQuca93htg2Vd1baGfTvD5rrHYH9grazrk1s65"
internal const val OTHER_IDENTITY = "64VKCEsdQnHvaKxVobZ2x4u93JJzuWi1SSDFdsCbVR9s"

internal fun transfer(
    amount: ULong = 100_000_000_000uL,
    complete: Boolean = true,
    details: String? = null,
    feeIncrease: Int = 0
) = parsed(
    ParsedStateTransitionKind.CreditTransfer(ByteArray(32) { 1 }, ByteArray(32) { 2 }, amount),
    complete,
    details,
    feeIncrease
)

internal fun parsed(
    kind: ParsedStateTransitionKind,
    complete: Boolean = true,
    details: String? = null,
    feeIncrease: Int = 0,
    kindName: String = "Kind"
) = ParsedStateTransition(kindName, ByteArray(32) { 1 }, false, feeIncrease, complete, TRANSITION, details, kind)

internal class FakeSigner : AppTransitionSigner {
    var identityId = OWNER
    var transition: ParsedStateTransition = transfer()
    var key = ReviewedKey(3, KeyPurpose.TRANSFER, SecurityLevel.CRITICAL, KeyType.ECDSA_SECP256K1)
    var hash = byteArrayOf(7)
    var reviewError: Exception? = null
    var signError: Exception? = null
    var outcome: () -> SubmitOutcome = { SubmitOutcome.Confirmed }
    var onSign: () -> Unit = {}
    var onSubmit: suspend () -> Unit = {}

    var reviews = 0
    val signedWith = mutableListOf<Int>()
    val signedHashes = mutableListOf<ByteArray>()

    /** Each submission's bytes and its "may have been sent" flag. */
    val submissions = mutableListOf<Pair<List<Byte>, Boolean>>()

    override suspend fun review(transition: ByteArray): TransitionReview {
        reviews++
        reviewError?.let { throw it }
        return TransitionReview(identityId, this.transition, hash, key)
    }

    override suspend fun sign(transition: ByteArray, reviewed: TransitionReview): SignedTransition {
        signError?.let { throw it }
        signedWith += reviewed.key.id
        signedHashes += reviewed.hash
        onSign()
        return SignedTransition(SIGNED_BYTES, TX_ID)
    }

    override suspend fun submit(signedBytes: ByteArray, mayHaveBeenSent: Boolean): SubmitOutcome {
        submissions += signedBytes.toList() to mayHaveBeenSent
        onSubmit()
        return outcome()
    }
}

/** Keeps records across "restarts": a new processor over the same store is a new process. */
internal class FakeStore : SignRecordStore {
    val records = mutableListOf<SignRecord>()
    val states = mutableListOf<SignRecordState>()
    var readError: Exception? = null
    var writeError: (SignRecordState?) -> Exception? = { null }

    override suspend fun find(network: DashConnectNetwork, hash: String): SignRecord? {
        readError?.let { throw it }
        return records.firstOrNull { it.network == network && it.hash == hash }
    }

    override suspend fun addIfAbsent(record: SignRecord): SignRecord {
        writeError(record.state)?.let { throw it }
        return find(record.network, record.hash) ?: record.also {
            records += it
            states += it.state
            refusals.remove(it.hash)
        }
    }

    override suspend fun update(
        record: SignRecord,
        state: SignRecordState,
        process: String,
        now: Long
    ): SignRecord? {
        writeError(state)?.let { throw it }
        val existing = find(record.network, record.hash) ?: return null
        records -= existing
        states += state
        return existing.with(state, process, now).also { records += it }
    }

    private val refusals = mutableMapOf<String, Refusal>()

    override suspend fun refuse(record: SignRecord, result: SubmitResult) {
        writeError(null)?.let { throw it }
        if (records.removeAll { it.network == record.network && it.hash == record.hash }) {
            refusals[record.hash] = Refusal(record.identityId, result)
        }
    }

    override fun refusal(network: DashConnectNetwork, hash: String): Refusal? = refusals[hash]

    fun reset() {
        records.clear()
        refusals.clear()
    }
}
